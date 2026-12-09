package com.fongmi.android.tv.player.engine;

import android.text.TextUtils;

import androidx.media3.exoplayer.hls.playlist.HlsAdsParser;

import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.BundledCaTrust;
import com.github.catvod.crawler.SpiderDebug;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response.Status;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * VLC 专用的 AES-128 HLS 明文代理。
 *
 * <p>这个 libvlc 构建的 adaptive demuxer 在拿到加密 HLS 的 key 和 ts 之后，native 解密环节失败
 * （{@code Failed to create demuxer 0x0}，全程无 crypt 模块介入），而 avformat demuxer 又没编进
 * FFmpeg 的 https protocol，两条 native 路都不通。本代理把 EXO 的 {@code Aes128DataSource} 逻辑前移到
 * HTTP 层：取 key、按分片序号做 AES-128-CBC 解密，输出去掉 {@code #EXT-X-KEY} 的明文 m3u8 和明文 TS，
 * 让 VLC 走它本来就擅长的普通 HLS 路径（这条路径已真机验证能解码出画面）。
 *
 * <p>支持两类单层 m3u8：（1）AES-128 加密流，取 key 解密后输出明文；（2）普通非加密流，
 * 原样透传分片但同样走本地缓存/预加载，让进度条能显示真实预加载区间。master playlist
 * （多码率）、fMP4（EXT-X-MAP）、byte range 一律返回 null，由调用方直接用原 URL，交给 VLC 原生处理。
 */
public final class VlcHlsProxy extends NanoHTTPD {

    private static final String TAG = "vlc-hls-proxy";
    private static final String MIME_M3U8 = "application/vnd.apple.mpegurl; charset=utf-8";
    private static final String MIME_TS = "video/MP2T";
    private static final long SESSION_TTL_MS = TimeUnit.MINUTES.toMillis(30);

    private static final long MAX_CACHE_BYTES = 128L * 1024 * 1024; // 内存缓存硬上限，防止 OOM
    /** 普通分片等预取的时间：拿不到就自己下，别为了省一次请求把播放卡住。 */
    private static final long AWAIT_INFLIGHT_MS = 2000;
    /**
     * 首帧那个分片等预取的时间。
     *
     * <p>prefetch head 在 VLC 来要之前的几十毫秒就开始了同一个分片的下载，2 秒放弃等于
     * 两份请求抢同一条带宽。实测一个 4.5MB 分片要 11 秒，所以这里给足时间。
     */
    private static final long AWAIT_FIRST_ITEM_MS = 15000;
    private static final int TS_PACKET_BYTES = 188;
    private static final long PRELOAD_WINDOW_MS = 5 * 60 * 1000L;   // 只预加载未来 5 分钟内的分片
    private static final int MAX_PRELOAD_PER_TICK = 40;             // 单次 tick 最多提交，防止雪崩
    /** proxy() 预改写的那份列表只交给 VLC 的第一次请求；超过这个时间就当作过期重新 fetch。 */
    private static final long SEED_TTL_MS = 5000;
    /**
     * 单段被删分片超过这个长度就放弃过滤。
     *
     * <p>去广算法是启发式的，一旦把正片误判成广告，删掉的是一整段连续分片，用户会直接丢内容；
     * 漏删广告只是多看几十秒。沿用上游同一取舍：宁可漏删，不可误删。
     */
    private static final long MAX_REMOVED_BLOCK_MS = 120_000;

    /** CODECS 的值内部含逗号（"avc1.64001f,mp4a.40.2"），不能用按逗号切分的通用 attr()。 */
    private static final java.util.regex.Pattern HLS_CODECS =
            java.util.regex.Pattern.compile("CODECS=\"([^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern HLS_RESOLUTION =
            java.util.regex.Pattern.compile("RESOLUTION=(\\d{2,5})x(\\d{2,5})", java.util.regex.Pattern.CASE_INSENSITIVE);

    private final OkHttpClient client;
    /** 分片专用：读超时放宽到 45 秒（慢 CDN 上单个分片可能要 30 秒以上）。 */
    private final OkHttpClient itemClient;
    private final Map<Integer, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Target> targets = new ConcurrentHashMap<>();
    private final AtomicInteger nextSession = new AtomicInteger();
    private final AtomicInteger nextTarget = new AtomicInteger();
    private volatile boolean started;

    /** 明文 TS 内存缓存：key=原始 ts URL，LRU，按字节淘汰。serveItem 命中即直接返回。 */
    private final LinkedHashMap<String, byte[]> cache = new LinkedHashMap<>(16, 0.75f, true);
    /** 在途 HTTP 调用，停播时全部取消（见 cancelRequests）。 */
    private final java.util.Set<okhttp3.Call> activeCalls = ConcurrentHashMap.newKeySet();
    private final AtomicLong cacheBytes = new AtomicLong();
    private final java.util.Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private volatile ExecutorService preloadExecutor;
    /**
     * 预加载线程池与缓存各自用独立锁，不跟 proxy() 的对象锁共用。
     *
     * <p>proxy() 是 synchronized 且里面有网络请求（列表 / 子列表 / key），慢源实测能持锁
     * 10~25 秒。主线程的 TimeChanged 会走 preloadAround → ensurePreloadExecutor，
     * 一旦共用同一把锁，主线程就跟着等十几秒，直接 ANR。
     */
    private final Object executorLock = new Object();
    private final Object cacheLock = new Object();
    private final AtomicInteger preloadGeneration = new AtomicInteger();
    private volatile long lastPreloadAtMs;

    /**
     * 最近一次 proxy() 从 m3u8 里读到的媒体信息（CODECS=/RESOLUTION=）。
     *
     * <p>VLC 播放本地代理地址时，{@code onNewVideoLayout} 只给 0x0、{@code IMedia.Track}
     * 也拿不到 codec，导致界面既没有分辨率、音频还显示 audio/x-unknown。m3u8 的
     * STREAM-INF 里本来就写着这两样，这里顺手解析出来给 VlcPlayer 兜底，不再多发一次请求。
     */
    private volatile MediaInfo mediaInfo = MediaInfo.EMPTY;

    /** 从实际分片的 PMT 里读到的音频编码（m3u8 没写 CODECS= 时的唯一来源）。 */
    private volatile String sniffedAudioCodec;
    private volatile Runnable audioCodecListener;

    /**
     * 第一个分片是否已经成功交给 VLC。
     *
     * <p>首帧之前不做窗口预加载：慢源（实测 20-38KB/s）上 4 线程预加载 + 40 个分片排队
     * 会把带宽从 VLC 正等着的那个分片手里抢走，实测就是这样把首分片拖到 20 秒读超时，
     * 结果时钟在走、画面永远不出来。播放真正拿到数据之后再预加载才有意义。
     */
    private volatile boolean servedFirstItem;

    public VlcHlsProxy() {
        super("127.0.0.1", 0);
        client = BundledCaTrust.apply(new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS))
                .build();
        // 分片走这个：慢源上单个分片可能要 30 秒以上（见 fetchBytes 注释）。
        itemClient = client.newBuilder()
                .readTimeout(45, TimeUnit.SECONDS)
                .build();
    }

    /**
     * 播放进度回调：预加载当前时间之后、窗口内尚未缓存的分片。
     * 开关/线程数/时长全部读 VLC 自己的预加载设置，与设置界面一致。
     */
    public void preloadAround(long positionMs) {
        if (!PreloadSetting.isPreload(PlayerSetting.VLC)) return;
        if (!servedFirstItem) return; // 首帧还没拿到，先让 VLC 把带宽用在正在播的分片上
        long now = System.currentTimeMillis();
        if (now - lastPreloadAtMs < 1500) return; // TimeChanged 很频繁，1.5s 节流
        lastPreloadAtMs = now;
        int sessionId = currentSessionId();
        Session s = sessions.get(sessionId);
        if (s == null || s.segments.isEmpty()) return;
        long start = Math.max(0, positionMs);
        long end = start + PRELOAD_WINDOW_MS;
        int submitted = 0;
        synchronized (cache) {
            for (Segment seg : s.segments) {
                if (submitted >= MAX_PRELOAD_PER_TICK) break;
                if (seg.endMs <= start) continue;      // 已播过
                if (seg.startMs >= end) break;         // 超出窗口（segments 按时间有序）
                if (seg.startMs <= start && seg.endMs > start) continue; // 正在播
                Target t = seg.target;
                if (t == null || cache.containsKey(t.url) || inFlight.contains(t.url)) continue;
                submitPreload(sessionId, t);
                submitted++;
            }
        }
        if (submitted > 0) log("preload submitted=%d pos=%dms cacheBytes=%d", submitted, positionMs, cacheBytes.get());
    }

    /** 切源/暂停停止时作废所有在途预加载任务。 */
    public void cancelPreload() {
        preloadGeneration.incrementAndGet();
    }

    /**
     * 取消所有在途 HTTP 请求。
     *
     * <p>停播时必须调用：libvlc 的 {@code stop()} 会等 access/demux 线程退出，而它们正
     * 阻塞在代理的读上（慢源分片 45 秒读超时）。不取消的话主线程跟着卡十几秒，
     * 系统直接判 ANR。取消后代理立刻返回错误，libvlc 的读也随之结束。
     */
    public void cancelRequests() {
        int count = activeCalls.size();
        for (okhttp3.Call call : activeCalls) {
            try {
                call.cancel();
            } catch (Throwable ignored) {
            }
        }
        activeCalls.clear();
        if (count > 0) log("cancelRequests n=%d", count);
    }

    /** 统一的调用入口：登记在途 Call，停播时才能一次性取消。 */
    private okhttp3.Response execute(OkHttpClient httpClient, okhttp3.Request request) throws IOException {
        final okhttp3.Call call = httpClient.newCall(request);
        activeCalls.add(call);
        okhttp3.Response response;
        try {
            response = call.execute();
        } catch (IOException | RuntimeException e) {
            activeCalls.remove(call);
            throw e;
        }
        final okhttp3.ResponseBody body = response.body();
        if (body == null) {
            activeCalls.remove(call);
            return response;
        }
        // execute() 只等到响应头，body 还要继续读（慢源单分片能读满 45 秒超时）。
        // Call 必须留到 body 关闭为止，否则 cancelRequests() 取消不到正在读的这一条，
        // vlc.stop() 就会无限等 input 线程退出 —— 实测 ANR：
        //   NanoHttpd Request Processor -> Http2Stream.waitForIo -> serveItem
        //   主线程 nativeStop -> input_Close -> vlc_join
        okhttp3.ResponseBody guarded = new okhttp3.ResponseBody() {
            @Override public okhttp3.MediaType contentType() { return body.contentType(); }

            @Override public long contentLength() { return body.contentLength(); }

            @Override public okio.BufferedSource source() { return body.source(); }

            @Override public void close() {
                activeCalls.remove(call);
                body.close();
            }
        };
        return response.newBuilder().body(guarded).build();
    }

    /**
     * 首帧分片先行：会话建好后立刻下载最前面几个分片。
     *
     * <p>与 preloadAround 的区别是这里不看预加载开关、也不看播放位置 —— VLC 马上就要
     * 播第一个分片，提前拿下来纯粹是把它和 libvlc 的初始化重叠起来，不额外耗流量。
     */
    private void prefetchHead(int sessionId, Session s, int count) {
        int submitted = 0;
        for (Segment seg : s.segments) {
            if (submitted >= count) break;
            Target t = seg.target;
            if (t == null || cache.containsKey(t.url) || inFlight.contains(t.url)) continue;
            submitPreload(sessionId, t);
            submitted++;
        }
        if (submitted > 0) log("prefetch head submitted=%d", submitted);
    }

    /** 最近一次 proxy() 解析到的 m3u8 媒体信息；没有解析到就返回 {@link MediaInfo#EMPTY}。 */
    public MediaInfo lastMediaInfo() {
        return mediaInfo;
    }

    /**
     * 从实际播放的分片里解析出的音频编码，如 mp4a.40.2 / ac-3；还没解析到返回 null。
     * 见 {@link VlcTsProbe}：libvlc 对本地代理地址不报音频 codec，m3u8 又常常不写 CODECS=。
     */
    public String sniffedAudioCodec() {
        return sniffedAudioCodec;
    }

    /** 音频编码解析出来时回调（在 HTTP 线程调用，调用方自己切主线程）。 */
    public void setAudioCodecListener(Runnable listener) {
        this.audioCodecListener = listener;
    }

    private void sniffAudioCodec(byte[] ts) {
        if (sniffedAudioCodec != null || ts == null) return;
        String codec = VlcTsProbe.audioCodec(ts);
        if (codec == null) return;
        sniffedAudioCodec = codec;
        log("sniffed audio codec=%s", codec);
        Runnable listener = audioCodecListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private int currentSessionId() {
        // 只保留一个活跃会话：新会话建立后旧的自然过期；取已建立的最大 id。
        int id = -1;
        for (Integer key : sessions.keySet()) if (key != null && key > id) id = key;
        return id;
    }

    private void submitPreload(int sessionId, Target t) {
        if (!inFlight.add(t.url)) return;
        int generation = preloadGeneration.get();
        ExecutorService executor = ensurePreloadExecutor();
        try {
            executor.execute(() -> {
                try {
                    if (generation != preloadGeneration.get()) return;
                    Session s = sessions.get(sessionId);
                    if (s == null) return;
                    byte[] plain = loadAndDecrypt(t, s);
                    if (plain == null) return;
                    if (generation != preloadGeneration.get()) return;
                    putCache(t.url, plain);
                } catch (Throwable e) {
                    log("preload failed url=%s err=%s", shortUrl(t.url), err(e));
                } finally {
                    inFlight.remove(t.url);
                }
            });
        } catch (Throwable e) {
            inFlight.remove(t.url);
        }
    }

    private ExecutorService ensurePreloadExecutor() {
        ExecutorService executor = preloadExecutor;
        if (executor != null && !executor.isShutdown()) return executor;
        synchronized (executorLock) {
            if (preloadExecutor == null || preloadExecutor.isShutdown()) {
                int threads = PreloadSetting.getPreloadThreads(PlayerSetting.VLC);
                preloadExecutor = Executors.newFixedThreadPool(Math.max(1, Math.min(4, threads)));
            }
            return preloadExecutor;
        }
    }

    private byte[] loadAndDecrypt(Target t, Session s) throws IOException {
        try (okhttp3.Response response = fetchBytes(t.url, s.headers)) {
            if (!response.isSuccessful() || response.body() == null) return null;
            byte[] body = response.body().bytes();
            if (t.key == null) return body;
            try {
                return decrypt(body, t.key, t.iv);
            } catch (Throwable e) {
                log("preload decrypt failed url=%s err=%s", shortUrl(t.url), err(e));
                return null;
            }
        }
    }

    private void putCache(String key, byte[] data) {
        if (data == null || data.length == 0) return;
        // 读设置放在锁外：SharedPreferences 可能落盘，别拖住持有 cache 锁的线程
        long limit = Math.min(MAX_CACHE_BYTES, PreloadSetting.getPreloadSizeBytes(PlayerSetting.VLC));
        if (data.length > limit) return;
        // cache 是 access-order 的 LinkedHashMap，不是并发容器：所有访问统一用 cache 这把锁，
        // 不再借用 proxy() 的对象锁（那把锁会被网络请求持有十几秒）。
        synchronized (cache) {
            byte[] old = cache.put(key, data);
            if (old != null) cacheBytes.addAndGet(-old.length);
            cacheBytes.addAndGet(data.length);
            while (cacheBytes.get() > limit && !cache.isEmpty()) {
                String eldest = cache.keySet().iterator().next();
                byte[] removed = cache.remove(eldest);
                if (removed != null) cacheBytes.addAndGet(-removed.length);
            }
        }
    }

    private byte[] getCache(String key) {
        synchronized (cache) {
            return cache.get(key);
        }
    }

    /**
     * 返回从 positionMs 往后、已缓存分片的连续终点（毫秒）。用于进度条显示真实预加载进度。
     * 只算连续区间：中间有分片没缓存就停在断点前，不虚报。没有代理会话时返回 C.TIME_UNSET。
     */
    public long bufferedEndMs(long positionMs) {
        int id = currentSessionId();
        Session s = sessions.get(id);
        if (s == null || s.segments.isEmpty()) return -1L; // C.TIME_UNSET
        long end = -1L;
        synchronized (cache) {
            for (Segment seg : s.segments) {
                if (seg.endMs <= positionMs) continue;    // 已播过的跳过
                if (!cache.containsKey(seg.target.url)) break; // 断点：后面的不算
                end = seg.endMs;
            }
        }
        return end;
    }

    /**
     * 探测 url 是否为受支持的单层 HLS（加密 AES-128 或普通非加密）。是则建立会话并返回本地代理 URL，
     * 否则返回 null（调用方直接用原 URL）。master/fMP4/byterange 不在支持范围；探测/取 key 失败降级返回 null。
     */
    public synchronized String proxy(String url, Map<String, String> headers) {
        long startedAt = System.currentTimeMillis();
        mediaInfo = MediaInfo.EMPTY; // 先清空，避免上一路的 codec/分辨率串到这一路
        sniffedAudioCodec = null;
        servedFirstItem = false;
        if (TextUtils.isEmpty(url)) return null;
        String lower = url.toLowerCase(Locale.US);
        if (!lower.contains(".m3u8")) return null;
        Map<String, String> safeHeaders = headers == null ? Map.of() : headers;
        Fetched fetched;
        try {
            ensureStarted();
            fetched = fetchText(url, safeHeaders);
        } catch (Throwable e) {
            // 被 stop() 的 cancelRequests 取消（用户快速切源时很常见）不能直接降级：
            // 降级后 VLC 直连上游，那条 TLS 读我们自己取消不了，下一次 stop 会卡在
            // input_Close 上十几秒，主线程直接 ANR。重试一次拿回代理。
            if (isCanceled(e)) {
                log("probe canceled, retry once url=%s", shortUrl(url));
                try {
                    fetched = fetchText(url, safeHeaders);
                } catch (Throwable again) {
                    log("probe retry failed, fallback to origin: %s", err(again));
                    return null;
                }
            } else {
                log("probe failed, fallback to origin: %s", err(e));
                return null;
            }
        }
        // 原始 URL 的文本：master 的 #EXT-X-MEDIA（音轨组）只在这一层能读到，
        // 下面探测子流会把 fetched 覆盖掉，所以先留一份。
        final String rootText = fetched.text;
        PlaylistKind kind = probe(fetched.text, fetched.finalUrl);
        String playUrl = fetched.finalUrl;
        Variant selected = null;
        // master（多码率）：选带宽最高的子 m3u8 再探测，让普通 master HLS 也走代理预加载。
        // 最多解析 2 层，防嵌套 master 死循环。
        for (int depth = 0; kind == PlaylistKind.MASTER && depth < 2; depth++) {
            Variant variant = selectVariant(fetched.text, fetched.finalUrl);
            if (variant == null || TextUtils.isEmpty(variant.url)) {
                log("master has no variant, fallback url=%s", shortUrl(url));
                return null;
            }
            selected = variant;
            playUrl = variant.url;
            try {
                fetched = fetchText(variant.url, safeHeaders);
            } catch (Throwable e) {
                if (isCanceled(e)) {
                    log("fetch variant canceled, retry once url=%s", shortUrl(variant.url));
                    try {
                        fetched = fetchText(variant.url, safeHeaders);
                    } catch (Throwable again) {
                        log("fetch variant retry failed, fallback: %s", err(again));
                        return null;
                    }
                } else {
                    log("fetch variant failed, fallback: %s", err(e));
                    return null;
                }
            }
            kind = probe(fetched.text, fetched.finalUrl);
            log("master depth=%d variant=%s kind=%s", depth + 1, shortUrl(variant.url), kind);
        }
        if (kind == PlaylistKind.UNSUPPORTED || kind == PlaylistKind.MASTER) {
            log("fmp4/byterange/unresolved hls, fallback to origin url=%s", shortUrl(url));
            return null;
        }
        byte[] key = null;
        byte[] iv = null;
        String keyUri = null;
        if (kind == PlaylistKind.ENCRYPTED) {
            CipherInfo cipher = detectCipher(fetched.text, fetched.finalUrl);
            if (cipher == null) {
                log("cipher vanished, fallback url=%s", shortUrl(url));
                return null;
            }
            try {
                key = fetchKey(cipher.keyUrl, safeHeaders);
                if (key == null || key.length != 16) {
                    log("bad key length, fallback key=%s", key == null ? -1 : key.length);
                    return null;
                }
                iv = cipher.iv;
                keyUri = cipher.keyUrl;
            } catch (Throwable e) {
                log("fetch key failed, fallback: %s", err(e));
                return null;
            }
        }
        int id = nextSession.incrementAndGet();
        // 用子 m3u8 的 URL 建会话：servePlaylist 会重新 fetch，必须拿到同一份单层列表而非 master。
        Session s = new Session(playUrl, safeHeaders, key, iv);
        s.keyUri = keyUri;
        sessions.put(id, s);
        prune();
        // VLC 拿到代理地址后马上就来要 index.m3u8，而这份列表刚刚已经下载过了：
        // 先改写好留给 servePlaylist 直接用，并把头两个分片丢进预加载。这样 VLC
        // 的第一个请求和第一个分片都不用再等一次往返，黑屏时间能少 0.5-1 秒。
        long seedStart = System.currentTimeMillis();
        RewriteResult seed = rewrite(fetched.finalUrl, fetched.text, id, s);
        if (seed != null) {
            s.seed = seed;
            s.seedAt = System.currentTimeMillis();
            prefetchHead(id, s, 1);
            log("seed ready ms=%d segments=%d", System.currentTimeMillis() - seedStart, seed.segments);
        }
        // 从 master 里解析出实际播放那一路的 RESOLUTION / CODECS，供 VlcPlayer 兜底。
        MediaInfo info = parseMediaInfo(selected == null ? null : selected.attributes, rootText);
        mediaInfo = info;
        String proxyUrl = baseUrl() + "/vlc/index.m3u8?s=" + id;
        log("enabled session=%d kind=%s key=%s url=%s proxy=%s info=%s ms=%d",
                id, kind, keyUri, shortUrl(playUrl), proxyUrl, info, System.currentTimeMillis() - startedAt);
        return proxyUrl;
    }

    public void clear() {
        cancelPreload();
        mediaInfo = MediaInfo.EMPTY;
        sniffedAudioCodec = null;
        servedFirstItem = false;
        sessions.clear();
        targets.clear();
        synchronized (cache) {
            cache.clear();
            cacheBytes.set(0);
        }
        inFlight.clear();
    }

    public void release() {
        clear();
        ExecutorService executor = preloadExecutor;
        if (executor != null) executor.shutdownNow();
        preloadExecutor = null;
        try {
            stop();
        } catch (Throwable ignored) {
        }
    }

    private synchronized void ensureStarted() throws IOException {
        if (started && getListeningPort() > 0) return;
        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        started = true;
        log("listening port=%d", getListeningPort());
    }

    private void prune() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> now - e.getValue().created > SESSION_TTL_MS);
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        try {
            if (uri.startsWith("/vlc/index.m3u8")) return servePlaylist(session);
            if (uri.startsWith("/vlc/item")) return serveItem(session);
        } catch (Throwable e) {
            log("serve error uri=%s err=%s", uri, err(e));
        }
        return noCache(newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "not found"));
    }

    /** 每次请求都重新取原始 m3u8：动态 key / 直播列表会变，不能用首次探测的快照。 */
    private Response servePlaylist(IHTTPSession hs) throws IOException {
        int id = parseInt(hs.getParms().get("s"), -1);
        Session s = sessions.get(id);
        if (s == null) return error("expired session");
        // 唯一例外：proxy() 刚刚下载并改写好的那一份，只交给第一次请求（TTL 内），
        // 之后一律重新 fetch，直播刷新与动态 key 的行为不受影响。
        RewriteResult seed = s.seed;
        if (seed != null) {
            s.seed = null;
            if (System.currentTimeMillis() - s.seedAt <= SEED_TTL_MS) {
                byte[] seeded = seed.playlist.getBytes(StandardCharsets.UTF_8);
                log("playlist session=%d segments=%d bytes=%d seed=true", id, seed.segments, seeded.length);
                return noCache(newFixedLengthResponse(Status.OK, MIME_M3U8, new ByteArrayInputStream(seeded), seeded.length));
            }
        }
        Fetched fetched = fetchText(s.url, s.headers);
        PlaylistKind kind = probe(fetched.text, fetched.finalUrl);
        if (kind == PlaylistKind.UNSUPPORTED || kind == PlaylistKind.MASTER) return error("unsupported playlist");
        if (kind == PlaylistKind.ENCRYPTED) {
            CipherInfo cipher = detectCipher(fetched.text, fetched.finalUrl);
            if (cipher == null) return error("cipher vanished");
            if (!TextUtils.equals(cipher.keyUrl, keyUrlOf(s))) {
                // 动态 key：key URI 变了就重新取并更新会话
                byte[] key;
                try {
                    key = fetchKey(cipher.keyUrl, s.headers);
                } catch (Throwable e) {
                    return error("fetch key failed: " + err(e));
                }
                if (key == null || key.length != 16) return error("bad key length");
                s.key = key;
                s.iv = cipher.iv;
                s.keyUri = cipher.keyUrl;
            }
        } else {
            // 普通明文 HLS：清掉可能残留的 key 状态，rewrite 会原样透传分片
            s.key = null;
            s.iv = null;
            s.keyUri = null;
        }
        RewriteResult result = rewrite(fetched.finalUrl, fetched.text, id, s);
        if (result == null) return error("playlist changed to unsupported format");
        byte[] data = result.playlist.getBytes(StandardCharsets.UTF_8);
        log("playlist session=%d segments=%d bytes=%d keyUri=%s", id, result.segments, data.length, shortUrl(s.keyUri));
        return noCache(newFixedLengthResponse(Status.OK, MIME_M3U8, new ByteArrayInputStream(data), data.length));
    }

    private Response serveItem(IHTTPSession hs) throws IOException {
        String tid = hs.getParms().get("id");
        Target target = tid == null ? null : targets.get(tid);
        if (target == null) return error("expired item");
        Session s = sessions.get(target.sessionId);
        if (s == null) return error("expired session");

        // 预加载命中：直接返回内存缓存的明文 TS，不再走网络
        byte[] cached = getCache(target.url);
        if (cached != null) {
            sniffAudioCodec(cached);
            servedFirstItem = true;
            return noCache(newFixedLengthResponse(Status.OK, MIME_TS, new ByteArrayInputStream(cached), cached.length));
        }
        // 这个分片正被预加载下载（proxy() 的 prefetchHead 或播放中的窗口预加载）：
        // 等它落地后直接吐缓存，不要为了同一个 URL 再开一次请求去抢带宽。
        cached = awaitInflight(target.url, servedFirstItem ? AWAIT_INFLIGHT_MS : AWAIT_FIRST_ITEM_MS);
        if (cached != null) {
            sniffAudioCodec(cached);
            servedFirstItem = true;
            log("item joined preload id=%s bytes=%d", tid, cached.length);
            return noCache(newFixedLengthResponse(Status.OK, MIME_TS, new ByteArrayInputStream(cached), cached.length));
        }
        byte[] body;
        try (okhttp3.Response response = fetchBytes(target.url, s.headers)) {
            if (!response.isSuccessful() || response.body() == null) {
                return error("item http " + response.code());
            }
            body = response.body().bytes();
        }
        byte[] plain;
        if (target.key == null) {
            plain = body;
        } else {
            try {
                plain = decrypt(body, target.key, target.iv);
            } catch (Throwable e) {
                log("decrypt failed id=%s bytes=%d err=%s", tid, body.length, err(e));
                plain = body; // 长度不是 16 倍数等异常：原样吐出，不让单分片异常打断整条流
            }
        }
        // 有些源在分片前面塞一段伪装头，VLC 会先 "lost synchro" 再 resync，
        // 每次重同步都带出 discontinuity，表现为播放中周期性重新缓冲。剥掉它。
        plain = stripTransportStreamPrefix(plain, tid);
        // 顺手把这次实际播放的分片也放进缓存
        putCache(target.url, plain);
        sniffAudioCodec(plain);
        servedFirstItem = true;
        return noCache(newFixedLengthResponse(Status.OK, MIME_TS, new ByteArrayInputStream(plain), plain.length));
    }

    /**
     * 等一个正在预加载的分片落地（最多 2 秒）。拿到就返回明文，拿不到返回 null，
     * 由调用方自己去下载 —— 预加载失败或太慢都不会把播放卡死。
     */
    private byte[] awaitInflight(String url, long timeoutMs) {
        if (!inFlight.contains(url)) return null;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            byte[] cached = getCache(url);
            if (cached != null) return cached;
            if (!inFlight.contains(url)) return getCache(url);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * 剥掉 TS 分片前面的伪装头，返回从第一个 188 字节对齐的 TS 包开始的数据。
     *
     * <p>实测这个源的首分片前面有 188 字节垃圾（正好一个 TS 包长度），VLC 日志：
     * {@code lost synchro at 0 / skipping 188 bytes of garbage at 0 / resynced at 188}。
     * 部分源还会用 PNG/BMP/JPEG 头伪装，通用扫描一样能命中。
     *
     * <p>⛔ 只在确实找到连续 5 个 188 对齐的 {@code 0x47} 时才剥；本来就从 TS 包开始、
     * 或找不到对齐点的，原样返回，不制造新故障面。
     */
    private byte[] stripTransportStreamPrefix(byte[] data, String tid) {
        int offset = findTransportStreamOffset(data, data.length);
        if (offset <= 0) return data;
        log("ts prefix stripped id=%s offset=%d bytes=%d->%d", tid, offset, data.length, data.length - offset);
        return java.util.Arrays.copyOfRange(data, offset, data.length);
    }

    /** 返回第一个「188 字节对齐的 MPEG-TS 起始偏移」，-1 表示本来就没壳或找不到。 */
    private static int findTransportStreamOffset(byte[] data, int length) {
        if (data == null || length < TS_PACKET_BYTES * 5) return -1;
        if (startsAtTransportStreamPacket(data, length)) return -1;
        for (int offset = 1; offset + TS_PACKET_BYTES * 4 < length; offset++) {
            if (data[offset] != 0x47) continue;
            boolean aligned = true;
            for (int k = 1; k <= 4; k++) {
                if (data[offset + TS_PACKET_BYTES * k] != 0x47) {
                    aligned = false;
                    break;
                }
            }
            if (aligned) return offset;
        }
        return -1;
    }

    private static boolean startsAtTransportStreamPacket(byte[] data, int length) {
        if (length < TS_PACKET_BYTES * 5) return false;
        for (int k = 0; k <= 4; k++) {
            if (data[TS_PACKET_BYTES * k] != 0x47) return false;
        }
        return true;
    }

    /**
     * 智能去广：点播列表里剔除广告分片。
     *
     * <p>算法本身在 media3 fork 的 {@link HlsAdsParser} 里，与 EXO / IJK 共用同一份实现：
     * 只处理带 {@code #EXT-X-ENDLIST} 的点播列表，靠分片路径分组或 {@code #EXT-X-DISCONTINUITY}
     * 分块，把明显偏离主群的块判为广告；判不出来就原样返回，不会误删。
     *
     * <p>必须在 rewrite() 之前做：分片时间轴（{@code s.segments}）与预加载窗口都按过滤后的
     * 列表重新累计，放到后面做会让 seek 和预加载整体偏移。
     */
    private String applyAdblock(String text, int sessionId) {
        if (!Setting.isAdblock()) return text;
        // 直播 / 没有 ENDLIST 的列表：算法本身会跳过，这里先挡掉省一次解析
        if (!text.toUpperCase(Locale.US).contains("#EXT-X-ENDLIST")) return text;
        try {
            String filtered = HlsAdsParser.process(text);
            if (TextUtils.equals(filtered, text)) return text;
            long removed = maxRemovedBlockMs(text, filtered);
            if (removed > MAX_REMOVED_BLOCK_MS) {
                log("adblock skipped session=%d reason=block-too-long removed=%dms", sessionId, removed);
                return text;
            }
            log("adblock filtered session=%d segments=%d->%d removedBlock=%dms bytes=%d->%d",
                    sessionId, countSegments(text), countSegments(filtered), removed, text.length(), filtered.length());
            return filtered;
        } catch (Throwable e) {
            log("adblock ignored session=%d err=%s", sessionId, err(e));
            return text;
        }
    }

    private static int countSegments(String text) {
        int count = 0;
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) count++;
        }
        return count;
    }

    /**
     * 过滤前后按 URI 顺序做子序列对齐，算出被删掉的连续分片最长有多少毫秒。
     *
     * <p>只用于长度闸门：判出来的块太长就整份放弃过滤。分片 URI 在两个列表里原样保留
     * （{@link HlsAdsParser} 只删行不改 URI），所以顺序匹配是可靠的。
     */
    private static long maxRemovedBlockMs(String original, String filtered) {
        List<String> sourceUris = new ArrayList<>();
        List<Long> sourceDurations = new ArrayList<>();
        List<String> keptUris = new ArrayList<>();
        List<Long> keptDurations = new ArrayList<>();
        collectSegments(original, sourceUris, sourceDurations);
        collectSegments(filtered, keptUris, keptDurations);
        if (keptUris.isEmpty() || keptUris.size() >= sourceUris.size()) return 0;
        long max = 0;
        long current = 0;
        int cursor = 0;
        for (int i = 0; i < sourceUris.size(); i++) {
            boolean kept = cursor < keptUris.size() && keptUris.get(cursor).equals(sourceUris.get(i));
            if (kept) {
                cursor++;
                max = Math.max(max, current);
                current = 0;
            } else {
                current += sourceDurations.get(i);
            }
        }
        return Math.max(max, current);
    }

    private static void collectSegments(String text, List<String> uris, List<Long> durations) {
        long pendingMs = 0;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF:")) {
                pendingMs = (long) (parseExtInf(line) * 1000);
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                uris.add(line);
                durations.add(pendingMs);
                pendingMs = 0;
            }
        }
    }

    /** 重写 m3u8：删掉 KEY 行，ts URI 改成本地明文 item URL，并记录每个分片的 key/IV。 */
    private RewriteResult rewrite(String playlistUrl, String text, int sessionId, Session s) {
        text = applyAdblock(text, sessionId);
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length() + 512);
        long mediaSequence = 0;
        int segmentIndex = 0;
        int segments = 0;
        int discontinuity = 0;
        double pendingDuration = 0;   // 最近一个 #EXTINF 的时长（秒）
        long elapsedMs = 0;           // 从 playlist 起始累计的时间
        List<Segment> parsed = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String raw = stripCr(lines[i]);
            String line = raw.trim();
            String upper = line.toUpperCase(Locale.US);
            if (upper.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = parseLongAttribute(line, -1);
                out.append(raw);
            } else if (upper.startsWith("#EXTINF:")) {
                pendingDuration = parseExtInf(line);
                out.append(raw);
            } else if (upper.startsWith("#EXT-X-KEY:")) {
                // 明文输出：整行剔除，VLC 不再尝试 native 解密
            } else if (upper.startsWith("#EXT-X-MAP:") || upper.startsWith("#EXT-X-BYTERANGE:")) {
                return null; // fMP4 / byte range 不在本代理支持范围
            } else if (upper.startsWith("#EXT-X-DISCONTINUITY")) {
                // 丢弃：分片已按顺序重写成代理内的明文 URL，实测跨标记的 PTS 是连续的（差一帧），
                // 保留只会让 VLC 每遇到一个就 "Ending demuxer stream" 重启一次 demux——
                // 源里常每 5 个分片（20s）就有一个，表现为播放中周期性卡顿。
                discontinuity++;
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                String targetUrl = resolve(playlistUrl, line);
                String tid = String.valueOf(nextTarget.incrementAndGet());
                long seq = mediaSequence + segmentIndex;
                byte[] iv = s.iv != null ? s.iv : sequenceIv(seq);
                Target target = new Target(sessionId, targetUrl, s.key, iv);
                targets.put(tid, target);
                long startMs = elapsedMs;
                long endMs = startMs + (long) (pendingDuration * 1000);
                parsed.add(new Segment(target, startMs, endMs));
                elapsedMs = endMs;
                out.append(baseUrl()).append("/vlc/item?s=").append(sessionId).append("&id=").append(tid);
                segmentIndex++;
                segments++;
                pendingDuration = 0;
            } else {
                out.append(raw);
            }
            if (i < lines.length - 1) out.append('\n');
        }
        if (discontinuity > 0) {
            log("playlist session=%d dropped %d EXT-X-DISCONTINUITY (pts is continuous)", sessionId, discontinuity);
        }
        // 保存分片时间轴，供 preloadAround 按播放进度挑未看的分片
        s.segments = parsed;
        return new RewriteResult(out.toString(), segments);
    }

    private static byte[] decrypt(byte[] cipherText, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        int usable = cipherText.length - (cipherText.length % 16);
        return cipher.doFinal(cipherText, 0, usable);
    }

    /** HLS 默认 IV：分片序号（十进制）的大端 128 位整数。 */
    private static byte[] sequenceIv(long seq) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 0 && seq != 0; i--) {
            iv[i] = (byte) (seq & 0xff);
            seq >>>= 8;
        }
        return iv;
    }

    /**
     * 判断 m3u8 类型：MASTER（多码率，需解析子列表）；fMP4/EXT-X-MAP、byterange 不支持；
     * 单层列表若有 AES-128 KEY 则 ENCRYPTED，否则 PLAIN。
     */
    private static PlaylistKind probe(String text, String playlistUrl) {
        if (TextUtils.isEmpty(text)) return PlaylistKind.UNSUPPORTED;
        boolean encrypted = false;
        boolean hasSegment = false;
        boolean master = false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            String upper = line.toUpperCase(Locale.US);
            if (upper.startsWith("#EXT-X-STREAM-INF")) {
                master = true;
                continue;
            }
            if (upper.startsWith("#EXT-X-MAP:") || upper.startsWith("#EXT-X-BYTERANGE:")) return PlaylistKind.UNSUPPORTED;
            if (upper.startsWith("#EXT-X-KEY:")) {
                String method = attr(line, "METHOD");
                if (!"AES-128".equalsIgnoreCase(method)) return PlaylistKind.UNSUPPORTED;
                if (TextUtils.isEmpty(attr(line, "URI"))) return PlaylistKind.UNSUPPORTED;
                encrypted = true;
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                hasSegment = true;
            }
        }
        if (master) return PlaylistKind.MASTER;
        if (!hasSegment) return PlaylistKind.UNSUPPORTED;
        return encrypted ? PlaylistKind.ENCRYPTED : PlaylistKind.PLAIN;
    }

    /**
     * 解析 master playlist：取带宽最高的子 m3u8（没有 BANDWIDTH 取第一个）。
     * 同时带回那条 #EXT-X-STREAM-INF 的属性行，因为 RESOLUTION/CODECS 只写在那里。
     */
    private static Variant selectVariant(String text, String playlistUrl) {
        Variant best = null;
        long bestBw = -1;
        boolean expectUri = false;
        long pendingBw = -1;
        String pendingLine = null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            String upper = line.toUpperCase(Locale.US);
            if (upper.startsWith("#EXT-X-STREAM-INF")) {
                expectUri = true;
                pendingBw = attrLong(line, "BANDWIDTH");
                pendingLine = line;
                continue;
            }
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (expectUri) {
                if (pendingBw > bestBw) {
                    bestBw = pendingBw;
                    best = new Variant(resolve(playlistUrl, line), pendingLine);
                }
                expectUri = false;
                pendingBw = -1;
                pendingLine = null;
            }
        }
        if (best == null && !TextUtils.isEmpty(text)) {
            // 兜底：master 无 STREAM-INF 配对时取第一个非注释行
            for (String raw : text.split("\n")) {
                String line = raw.trim();
                if (!line.isEmpty() && !line.startsWith("#")) return new Variant(resolve(playlistUrl, line), null);
            }
        }
        return best;
    }

    /**
     * 从 m3u8 文本里读媒体信息：RESOLUTION 与 CODECS 来自实际播放那条 STREAM-INF；
     * 音轨组（#EXT-X-MEDIA:TYPE=AUDIO）单独声明的 CODECS 只在没有时补位。
     * 单层 media playlist 没有这些属性，返回 {@link MediaInfo#EMPTY}。
     */
    private static MediaInfo parseMediaInfo(String variantAttributes, String rootText) {
        String videoCodec = null;
        String audioCodec = null;
        int width = 0;
        int height = 0;
        if (!TextUtils.isEmpty(variantAttributes)) {
            java.util.regex.Matcher resolution = HLS_RESOLUTION.matcher(variantAttributes);
            if (resolution.find()) {
                width = parseInt(resolution.group(1), 0);
                height = parseInt(resolution.group(2), 0);
            }
            java.util.regex.Matcher codecs = HLS_CODECS.matcher(variantAttributes);
            if (codecs.find()) {
                for (String codec : codecs.group(1).split(",")) {
                    String value = codec.trim().toLowerCase(Locale.US);
                    if (value.isEmpty()) continue;
                    if (videoCodec == null && isVideoCodec(value)) videoCodec = value;
                    else if (audioCodec == null && isAudioCodec(value)) audioCodec = value;
                }
            }
        }
        if (audioCodec == null && !TextUtils.isEmpty(rootText)) {
            for (String raw : rootText.split("\n")) {
                String line = raw.trim();
                if (!line.toUpperCase(Locale.US).startsWith("#EXT-X-MEDIA")) continue;
                java.util.regex.Matcher codecs = HLS_CODECS.matcher(line);
                if (!codecs.find()) continue;
                for (String codec : codecs.group(1).split(",")) {
                    String value = codec.trim().toLowerCase(Locale.US);
                    if (isAudioCodec(value)) {
                        audioCodec = value;
                        break;
                    }
                }
                if (audioCodec != null) break;
            }
        }
        if (videoCodec == null && audioCodec == null && width <= 0) return MediaInfo.EMPTY;
        return new MediaInfo(videoCodec, audioCodec, width, height);
    }

    private static boolean isVideoCodec(String value) {
        return value.startsWith("avc") || value.startsWith("hvc") || value.startsWith("hev")
                || value.startsWith("dvh") || value.startsWith("av01") || value.startsWith("vp0")
                || value.startsWith("mp4v");
    }

    private static boolean isAudioCodec(String value) {
        return value.startsWith("mp4a") || value.startsWith("ac-3") || value.startsWith("ec-3")
                || value.startsWith("opus") || value.startsWith("flac") || value.startsWith("vorbis")
                || value.startsWith("dts") || value.startsWith("mp3") || value.startsWith("alac");
    }

    private static long attrLong(String line, String name) {
        String target = name.toUpperCase(Locale.US);
        for (String part : line.substring(Math.min(line.indexOf(':') + 1, line.length())).split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if (!part.substring(0, eq).trim().toUpperCase(Locale.US).equals(target)) continue;
            try {
                return Long.parseLong(part.substring(eq + 1).trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private static CipherInfo detectCipher(String text, String playlistUrl) {
        if (TextUtils.isEmpty(text)) return null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            String upper = line.toUpperCase(Locale.US);
            if (upper.startsWith("#EXT-X-STREAM-INF") || upper.startsWith("#EXT-X-MAP:")
                    || upper.startsWith("#EXT-X-BYTERANGE:")) return null;
            if (upper.startsWith("#EXT-X-KEY:")) {
                String method = attr(line, "METHOD");
                if (!"AES-128".equalsIgnoreCase(method)) return null;
                String uri = attr(line, "URI");
                if (TextUtils.isEmpty(uri)) return null;
                String ivHex = attr(line, "IV");
                byte[] iv = null;
                if (!TextUtils.isEmpty(ivHex)) {
                    iv = hexToBytes(ivHex);
                    if (iv == null || iv.length != 16) return null;
                }
                return new CipherInfo(resolve(playlistUrl, uri), iv);
            }
        }
        return null;
    }

    private Fetched fetchText(String url, Map<String, String> headers) throws IOException {
        try (okhttp3.Response r = fetch(url, headers)) {
            if (!r.isSuccessful() || r.body() == null) throw new IOException("http " + r.code());
            String finalUrl = r.request().url().toString();
            return new Fetched(r.body().string(), finalUrl);
        }
    }

    private byte[] fetchKey(String url, Map<String, String> headers) throws IOException {
        try (okhttp3.Response r = fetch(url, headers)) {
            if (!r.isSuccessful() || r.body() == null) throw new IOException("http " + r.code());
            return r.body().bytes();
        }
    }

    /**
     * 分片下载单独放宽读超时。
     *
     * <p>4K 类源的境外节点实测只有 20-38KB/s，一个 700KB 分片要 20-35 秒，用 20 秒的
     * 默认读超时必然失败（日志里就是 SocketTimeoutException，随后 VLC 报
     * "Failed to create demuxer"）。列表本身仍然用 20 秒，慢的列表没有等待价值。
     */
    private okhttp3.Response fetchBytes(String url, Map<String, String> headers) throws IOException {
        Request.Builder b = new Request.Builder().url(url);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (!TextUtils.isEmpty(e.getKey()) && !TextUtils.isEmpty(e.getValue())) b.header(e.getKey(), e.getValue());
        }
        return execute(itemClient, b.build());
    }

    private okhttp3.Response fetch(String url, Map<String, String> headers) throws IOException {
        Request.Builder b = new Request.Builder().url(url);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (!TextUtils.isEmpty(e.getKey()) && !TextUtils.isEmpty(e.getValue())) b.header(e.getKey(), e.getValue());
        }
        return execute(client, b.build());
    }

    /** okhttp 的 call.cancel() 会抛 IOException("Canceled")，也可能包一层 InterruptedIOException。 */
    private static boolean isCanceled(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.io.InterruptedIOException) return true;
            String message = t.getMessage();
            if (message != null && message.contains("Canceled")) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    private String keyUrlOf(Session s) {
        return s.keyUri;
    }

    private static String resolve(String base, String uri) {
        try {
            return URI.create(base).resolve(uri).toString();
        } catch (Throwable e) {
            return uri;
        }
    }

    private static String attr(String line, String name) {
        String target = name.toUpperCase(Locale.US);
        for (String part : line.substring(Math.min(line.indexOf(':') + 1, line.length())).split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String key = part.substring(0, eq).trim().toUpperCase(Locale.US);
            if (!key.equals(target)) continue;
            String value = part.substring(eq + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) value = value.substring(1, value.length() - 1);
            return value;
        }
        return null;
    }

    private static long parseLongAttribute(String line, int def) {
        int colon = line.indexOf(':');
        if (colon < 0) return def;
        try {
            return Long.parseLong(line.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** 解析 #EXTINF:10.5,xxx 里的时长（秒）。 */
    private static double parseExtInf(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) return 0;
        String value = line.substring(colon + 1).trim();
        int comma = value.indexOf(',');
        if (comma >= 0) value = value.substring(0, comma).trim();
        try {
            double d = Double.parseDouble(value);
            return Double.isFinite(d) && d > 0 ? d : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static byte[] hexToBytes(String hex) {
        String h = hex.startsWith("0x") || hex.startsWith("0X") ? hex.substring(2) : hex;
        if (h.length() % 2 != 0) return null;
        try {
            byte[] out = new byte[h.length() / 2];
            for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int parseInt(String value, int def) {
        try {
            return value == null ? def : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String stripCr(String s) {
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + getListeningPort();
    }

    private static Response noCache(Response r) {
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    private static Response error(String text) {
        return noCache(newFixedLengthResponse(Status.INTERNAL_ERROR, MIME_PLAINTEXT, text == null ? "" : text));
    }

    private static String shortUrl(String url) {
        if (TextUtils.isEmpty(url)) return "";
        return url.length() <= 96 ? url : url.substring(0, 96) + "...";
    }

    private static String err(Throwable e) {
        return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
    }

    private static void log(String format, Object... args) {
        // 用 Log.d 直接输出，不受 debug 开关限制（SpiderDebug 在 debug 关闭时不落 logcat），
        // 这样真机上代理的探测/取 key/serve 全过程都能抓到，便于定位。
        try {
            android.util.Log.d("VlcHlsProxy", String.format(java.util.Locale.US, format, args));
        } catch (Throwable ignored) {
        }
        SpiderDebug.log(TAG, format, args);
    }

    private enum PlaylistKind {ENCRYPTED, PLAIN, MASTER, UNSUPPORTED}

    private static final class Fetched {
        final String text;
        final String finalUrl;

        Fetched(String text, String finalUrl) {
            this.text = text;
            this.finalUrl = finalUrl;
        }
    }

    /** master playlist 里选中的子流：URL + 那条 #EXT-X-STREAM-INF 的属性行。 */
    private static final class Variant {
        final String url;
        final String attributes;

        Variant(String url, String attributes) {
            this.url = url;
            this.attributes = attributes;
        }
    }

    /**
     * m3u8 里能直接读到的媒体信息。VLC 播放本地代理地址时拿不到这些，需要由播放列表兜底。
     * 字段全部为 null/0 时即 {@link #EMPTY}。
     */
    public static final class MediaInfo {
        public static final MediaInfo EMPTY = new MediaInfo(null, null, 0, 0);

        public final String videoCodec; // 如 avc1.64001f / hvc1.1.6.L120.90
        public final String audioCodec; // 如 mp4a.40.2 / ec-3
        public final int width;
        public final int height;

        MediaInfo(String videoCodec, String audioCodec, int width, int height) {
            this.videoCodec = videoCodec;
            this.audioCodec = audioCodec;
            this.width = width;
            this.height = height;
        }

        public boolean hasResolution() {
            return width > 0 && height > 0;
        }

        public boolean isEmpty() {
            return videoCodec == null && audioCodec == null && !hasResolution();
        }

        @Override
        public String toString() {
            return "video=" + videoCodec + " audio=" + audioCodec + " size=" + width + "x" + height;
        }
    }

    private static final class CipherInfo {
        final String keyUrl;
        final byte[] iv;

        CipherInfo(String keyUrl, byte[] iv) {
            this.keyUrl = keyUrl;
            this.iv = iv;
        }
    }

    private static final class Session {
        final String url;
        final Map<String, String> headers;
        final long created = System.currentTimeMillis();
        byte[] key;
        byte[] iv;
        String keyUri;
        List<Segment> segments = new ArrayList<>(); // 按播放时间有序
        /**
         * proxy() 探测时已经下载并改写好的列表。VLC 紧接着就来要 index.m3u8，
         * 直接把它交出去，省掉一次完全相同的往返；只用一次，之后仍走实时 fetch，
         * 动态 key / 直播列表的语义不变。
         */
        RewriteResult seed;
        long seedAt;

        Session(String url, Map<String, String> headers, byte[] key, byte[] iv) {
            this.url = url;
            this.headers = headers;
            this.key = key;
            this.iv = iv;
        }
    }

    /** 一个分片在播放时间轴上的位置。 */
    private static final class Segment {
        final Target target;
        final long startMs;
        final long endMs;

        Segment(Target target, long startMs, long endMs) {
            this.target = target;
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    private static final class Target {
        final int sessionId;
        final String url;
        final byte[] key;
        final byte[] iv;

        Target(int sessionId, String url, byte[] key, byte[] iv) {
            this.sessionId = sessionId;
            this.url = url;
            this.key = key;
            this.iv = iv;
        }
    }

    private static final class RewriteResult {
        final String playlist;
        final int segments;

        RewriteResult(String playlist, int segments) {
            this.playlist = playlist;
            this.segments = segments;
        }
    }
}
