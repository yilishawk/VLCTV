package com.fongmi.android.tv.player.engine;

import android.content.Context;
import android.net.Uri;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;

import com.github.catvod.crawler.SpiderDebug;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.SimpleBasePlayer;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;

import com.fongmi.android.tv.App;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Media3 {@link SimpleBasePlayer} adapter around LibVLC.
 *
 * <p>Keeps the rest of the app untouched: the app only talks to the media3 Player
 * interface, while VLC does the actual decoding/rendering. This is the same shape
 * used by IjkSimplePlayer and MpvPlayer in this project.
 */
@UnstableApi
class VlcPlayer extends SimpleBasePlayer implements MediaPlayer.EventListener, IVLCVout.OnNewVideoLayoutListener {

    private static final String TAG = "VlcPlayer";

    private static final AtomicBoolean NATIVE_LOG_CAPTURED = new AtomicBoolean(false);

    private static final Commands COMMANDS = new Commands.Builder()
            .add(COMMAND_PLAY_PAUSE)
            .add(COMMAND_PREPARE)
            .add(COMMAND_STOP)
            .add(COMMAND_RELEASE)
            .add(COMMAND_SET_REPEAT_MODE)
            .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(COMMAND_GET_TIMELINE)
            .add(COMMAND_GET_METADATA)
            .add(COMMAND_SET_MEDIA_ITEM)
            .add(COMMAND_CHANGE_MEDIA_ITEMS)
            .add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_DEFAULT_POSITION)
            .add(COMMAND_GET_VOLUME)
            .add(COMMAND_SET_VOLUME)
            .add(COMMAND_SET_SPEED_AND_PITCH)
            .add(COMMAND_SET_VIDEO_SURFACE)
            .add(COMMAND_GET_TRACKS)
            .build();

    private final LibVLC libVLC;
    private final MediaPlayer vlc;
    private final int decode;
    private final VlcHlsProxy hlsProxy;
    private final VlcFileProxy fileProxy;

    private MediaItem mediaItem;
    private Object videoOutput;
    private PlaybackParameters playbackParameters = PlaybackParameters.DEFAULT;
    private PlaybackException playerError;
    private Tracks currentTracks = Tracks.EMPTY;
    private VlcTrackCatalog trackCatalog = new VlcTrackCatalog();
    private VideoSize videoSize = VideoSize.UNKNOWN;
    // media3/PlayerView must never see 0x0: a transient UNKNOWN makes PlayerView
    // reset the content-frame aspect ratio and the picture jumps between sizes.
    // Keep the last known good size published until a real one arrives.
    private VideoSize publishedVideoSize = VideoSize.UNKNOWN;
    private int playbackState = Player.STATE_IDLE;
    private boolean playWhenReady = true;
    private boolean loading;
    private boolean repeatOne;
    private boolean prepared;
    private boolean newlyRenderedFirstFrame;
    private float volume = 1f;
    private long pendingSeekMs = C.TIME_UNSET;

    VlcPlayer(int decode) {
        super(Looper.getMainLooper());
        this.decode = decode;
        Context context = App.get();
        List<String> args = new ArrayList<>();
        args.add("--no-video-title-show");
        args.add("--network-caching=1000");
        args.add("--no-osd");
        if (decode == PlayerEngine.SOFT) args.add("--avcodec-hw=none");
        // Android 6 系统信任库没有 Let's Encrypt 的 ISRG Root X1（API 25 才加入），
        // VLC native 只读系统 CA（so 内不带根），导致 LE 新链的源全部在打开阶段失败。
        // 复用 app 自带的 Mozilla CA 包，让 VLC 的 gnutls 也能验通这些链。
        String trustDir = prepareBundledTrustDir(context);
        if (trustDir != null) args.add("--gnutls-dir-trust=" + trustDir);
        // VLC native 日志默认走 Android logcat，不是 logcat 的反面：libvlc Android 构建里
        // --file-logging 即使参数存在也不会真正落盘（实测 vlc-native.log 为 0 字节）。
        // 所以 debug 时用 --verbose=2 提高 native 输出级别，再由 prepareNativeLog() 捕获 logcat 写文件。
        if (com.fongmi.android.tv.setting.Setting.isDebugLog()) args.add("--verbose=2");
        prepareNativeLog(context);
        libVLC = new LibVLC(context, args);
        vlc = new MediaPlayer(libVLC);
        vlc.setEventListener(this);
        hlsProxy = new VlcHlsProxy();
        // The audio codec of a proxied stream is only known once the first segment has
        // been parsed (PMT sniff). Refresh the track list then, but never before
        // playback is ready - the track arrays are empty and would blank the dialog.
        hlsProxy.setAudioCodecListener(() -> new android.os.Handler(Looper.getMainLooper()).post(() -> {
            if (prepared) refreshTracks();
        }));
        fileProxy = new VlcFileProxy();
    }

    /** debug 开启时捕获 logcat 里的 VLC native 日志到文件，供 /debug/vlc 导出。只启动一次。 */
    private static void prepareNativeLog(Context context) {
        if (!com.fongmi.android.tv.setting.Setting.isDebugLog()) return;
        if (NATIVE_LOG_CAPTURED.compareAndSet(false, true)) {
            File file = new File(context.getFilesDir(), "vlc-native.log");
            try {
                new FileOutputStream(file, false).close();
                Thread thread = new Thread(() -> captureLogcat(file), "vlc-native-log");
                thread.setDaemon(true);
                thread.start();
                SpiderDebug.log("vlc-native", "capture started file=%s", file.getAbsolutePath());
            } catch (Throwable e) {
                SpiderDebug.log("vlc-native", "start failed %s: %s", e.getClass().getSimpleName(), e.getMessage() == null ? "" : e.getMessage());
            }
        }
    }

    /** 过滤 VLC 相关 tag 的 logcat 行写入文件；VLC native 日志的 tag 不固定，用宽松匹配。 */
    private static void captureLogcat(File file) {
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"logcat", "-v", "threadtime"});
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                 java.io.Writer writer = new java.io.OutputStreamWriter(new FileOutputStream(file, true), java.nio.charset.StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("VLC") || line.contains("vlc") || line.contains("GnuTLS") || line.contains("gnutls") || line.contains("libvlc")) {
                        writer.write(line);
                        writer.write('\n');
                        writer.flush();
                    }
                }
            }
        } catch (Throwable e) {
            SpiderDebug.log("vlc-native", "capture failed %s: %s", e.getClass().getSimpleName(), e.getMessage() == null ? "" : e.getMessage());
        } finally {
            if (process != null) process.destroy();
        }
    }

    /** 把 assets/cacert.pem 落到 filesDir 供 VLC gnutls 读取；失败返回 null，退回系统行为。 */
    private static String prepareBundledTrustDir(Context context) {
        File dir = new File(context.getFilesDir(), "vlc-trust");
        File target = new File(dir, "cacert.pem");
        try {
            if (!target.exists() || target.length() == 0) {
                if (!dir.exists() && !dir.mkdirs()) {
                    SpiderDebug.log("vlc-trust", "mkdir failed %s", dir.getAbsolutePath());
                    return null;
                }
                try (InputStream in = context.getAssets().open("cacert.pem");
                     OutputStream out = new FileOutputStream(target)) {
                    byte[] buffer = new byte[16384];
                    int count;
                    while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                }
            }
            SpiderDebug.log("vlc-trust", "ready dir=%s size=%d sdk=%d", dir.getAbsolutePath(), target.length(), android.os.Build.VERSION.SDK_INT);
            return dir.getAbsolutePath();
        } catch (Throwable e) {
            SpiderDebug.log("vlc-trust", "failed %s: %s", e.getClass().getSimpleName(), e.getMessage() == null ? "" : e.getMessage());
            return null;
        }
    }

    int getDecode() {
        return decode;
    }

    Tracks getCurrentTracksSnapshot() {
        return currentTracks;
    }

    @Nullable
    Format getSelectedVideoFormatSnapshot() {
        Format format = findSelectedFormat(C.TRACK_TYPE_VIDEO);
        return format;
    }

    @Nullable
    Format getSelectedAudioFormatSnapshot() {
        return findSelectedFormat(C.TRACK_TYPE_AUDIO);
    }

    private Format findSelectedFormat(int trackType) {
        if (currentTracks == null) return null;
        for (Tracks.Group group : currentTracks.getGroups()) {
            if (group.getType() != trackType) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i)) return group.getTrackFormat(i);
            }
        }
        return null;
    }

    String getErrorMessageSnapshot() {
        return playerError == null ? "" : String.valueOf(playerError.getMessage());
    }

    boolean isLiveSnapshot() {
        long duration = durationMs();
        return duration == C.TIME_UNSET || duration < java.util.concurrent.TimeUnit.MINUTES.toMillis(1);
    }

    @Override
    protected State getState() {
        int state = playbackState;
        boolean isLoading = loading && state != Player.STATE_IDLE && state != Player.STATE_ENDED;
        boolean firstFrame = newlyRenderedFirstFrame;
        newlyRenderedFirstFrame = false;
        State.Builder builder = new State.Builder()
                .setAvailableCommands(COMMANDS)
                .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(state)
                .setIsLoading(isLoading)
                .setPlayerError(playerError)
                .setRepeatMode(repeatOne ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF)
                .setPlaybackParameters(playbackParameters)
                .setVideoSize(publishedVideoSize)
                .setNewlyRenderedFirstFrame(firstFrame)
                .setVolume(volume)
                .setPlaylist(mediaItem == null ? ImmutableList.of() : ImmutableList.of(mediaItemData()))
                .setCurrentMediaItemIndex(mediaItem == null ? C.INDEX_UNSET : 0);
        if (mediaItem != null) {
            long duration = durationMs();
            long position = positionMs();
            // 预加载代理（HLS 分片 / 单文件 Range）已缓存的连续终点显示真实预加载进度；
            // 两个代理同一时刻只有一个有会话，取较大值即可；都无会话维持原来的 +1s。
            long hlsEnd = hlsProxy.bufferedEndMs(position);
            long fileEnd = duration == C.TIME_UNSET ? -1L : fileProxy.bufferedEndMs(position, duration);
            long proxyEnd = Math.max(hlsEnd, fileEnd);
            long buffered = proxyEnd >= 0
                    ? Math.max(position, Math.min(duration == C.TIME_UNSET ? proxyEnd : duration, proxyEnd))
                    : Math.max(position, Math.min(duration == C.TIME_UNSET ? position : duration, position + 1000));
            builder.setContentPositionMs(isPlayingInternal()
                    ? PositionSupplier.getExtrapolating(position, playbackParameters.speed)
                    : PositionSupplier.getConstant(position));
            builder.setContentBufferedPositionMs(PositionSupplier.getConstant(buffered));
            builder.setTotalBufferedDurationMs(PositionSupplier.getConstant(Math.max(0, buffered - position)));
        }
        return builder.build();
    }

    private MediaItemData mediaItemData() {
        long duration = durationMs();
        return new MediaItemData.Builder(mediaItem.mediaId)
                .setMediaItem(mediaItem)
                .setMediaMetadata(mediaItem.mediaMetadata)
                .setDurationUs(duration == C.TIME_UNSET ? C.TIME_UNSET : duration * 1000)
                .setIsSeekable(true)
                .setIsDynamic(false)
                .setTracks(currentTracks)
                .build();
    }

    private long durationMs() {
        if (!prepared) return C.TIME_UNSET;
        long length = vlc.getLength();
        return length > 0 ? length : C.TIME_UNSET;
    }

    private long positionMs() {
        if (!prepared) return 0;
        long time = vlc.getTime();
        return Math.max(0, time);
    }

    private boolean isPlayingInternal() {
        return prepared && playbackState == Player.STATE_READY && vlc.isPlaying();
    }

    private int openGeneration;

    private void openCurrent() {
        if (mediaItem == null) return;
        String url = mediaItem.localConfiguration == null ? null : mediaItem.localConfiguration.uri.toString();
        if (url == null || url.isEmpty()) {
            playerError = new PlaybackException("VLC empty url", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS);
            invalidateState();
            return;
        }
        final int generation = ++openGeneration;
        hlsProxy.cancelPreload(); // 作废上一线路的在途预加载
        fileProxy.cancelPreload();
        // 探测要在后台线程做（播放器回调在主线程）：
        // - m3u8：AES-128 加密流本 libvlc native 解不了，普通单层 m3u8 也走本地代理以便预加载；
        // - 其它 http(s) 单文件（mp4/flv…）：走 VlcFileProxy 做 Range 分段预加载。
        // 探测失败/不支持一律用原 URL，影响面压到最小。
        String lower = url.toLowerCase(java.util.Locale.US);
        boolean hls = lower.contains(".m3u8");
        boolean single = !hls && (lower.startsWith("http://") || lower.startsWith("https://"));
        if (hls || single) {
            Map<String, String> headers = com.fongmi.android.tv.player.exo.ExoUtil.extractHeaders(mediaItem);
            new Thread(() -> {
                // Probe through the proxies only. VlcHlsProxy already downloads the m3u8,
                // so it reads CODECS=/RESOLUTION= out of that same response - the old code
                // issued a second OkHttp request just to parse CODECS=. Do NOT call
                // Media.parse() here: concurrent libvlc parse stalls nativeStop() on the
                // main thread when the user switches episode (observed ANR at 10:58).
                String playable = hls ? hlsProxy.proxy(url, headers) : fileProxy.proxy(url, headers);
                VlcHlsProxy.MediaInfo info = hls ? hlsProxy.lastMediaInfo() : VlcHlsProxy.MediaInfo.EMPTY;
                VlcTrackCatalog playlistCatalog = catalogFromMediaInfo(info);
                final String resolved = playable == null ? url : playable;
                new android.os.Handler(Looper.getMainLooper()).post(() -> {
                    if (generation != openGeneration) return; // 已被后续切源取代，丢弃
                    trackCatalog = playlistCatalog;
                    // Playing the local proxy URL makes VLC report video=0x0 visible=0x0
                    // (see the "layout cb" log), so the resolution never reaches the UI.
                    // Fall back to the playlist's RESOLUTION= for both the size label and
                    // the content-frame aspect ratio.
                    applyPlaylistVideoSize(info.width, info.height);
                    openUrl(resolved);
                });
            }, "vlc-source-resolve").start();
            // 探测期间先把状态置为缓冲，避免界面以为还在播上一个源
            prepared = false;
            loading = true;
            playbackState = Player.STATE_BUFFERING;
            invalidateState();
            return;
        }
        trackCatalog = new VlcTrackCatalog();
        openUrl(url);
    }

    private void openUrl(String url) {
        vlc.stop();
        // Switching source destroys the old Vout. Detach the views so the new Vout
        // can bind its own Surface; otherwise areViewsAttached() stays true and
        // attachOutput() is skipped, leaving the previous source's last frame on screen.
        clearOutput();
        // 不要在这里 clear()：加密流的 session 是后台 proxy() 刚建的，
        // 清掉它会导致 VLC 访问 /vlc/index.m3u8 时 expired。proxy() 内已有 TTL prune。
        releaseMedia();
        Media media = new Media(libVLC, Uri.parse(url));
        if (decode == PlayerEngine.SOFT) media.setHWDecoderEnabled(false, false);
        if (repeatOne) media.addOption(":input-repeat=65535");
        prepared = false;
        loading = true;
        playbackState = Player.STATE_BUFFERING;
        playerError = null;
        vlc.setMedia(media);
        media.release();
        attachOutput();
        if (playWhenReady) vlc.play();
        invalidateState();
    }

    private void releaseMedia() {
        org.videolan.libvlc.interfaces.IMedia media = vlc.getMedia();
        if (media != null) media.release();
    }

    private void attachOutput() {
        IVLCVout vout = vlc.getVLCVout();
        if (videoOutput == null || vout.areViewsAttached()) return;
        try {
            if (videoOutput instanceof SurfaceView surfaceView) {
                vout.setVideoView(surfaceView);
            } else if (videoOutput instanceof TextureView textureView) {
                vout.setVideoView(textureView);
            } else if (videoOutput instanceof SurfaceHolder holder) {
                vout.setVideoSurface((Surface) null, holder);
            } else if (videoOutput instanceof Surface surface) {
                vout.setVideoSurface(surface, null);
            } else {
                return;
            }
            if (videoOutput instanceof View view) view.addOnLayoutChangeListener(layoutListener);
            vout.attachViews(this);
            Log.d(TAG, "attachOutput " + describeOutput(videoOutput));
        } catch (Throwable error) {
            clearOutput();
        }
    }

    /**
     * VLC reports the decoded video geometry here. Feed the display aspect ratio into
     * media3's VideoSize so PlayerView lays out the SurfaceView correctly, and tell VLC
     * the ACTUAL surface pixel size via setWindowSize. Passing the decoded video size
     * (the old behaviour) makes VLC lay the picture out as if the window were 1920x1080
     * while the surface is only e.g. 960x540, producing a shrunken, corner-anchored
     * image in fullscreen.
     */
    @Override
    public void onNewVideoLayout(IVLCVout vout, int width, int height,
                                 int visibleWidth, int visibleHeight, int sarNum, int sarDen) {
        int w = visibleWidth > 0 ? visibleWidth : width;
        int h = visibleHeight > 0 ? visibleHeight : height;
        Log.d(TAG, "layout cb video=" + width + "x" + height + " visible=" + w + "x" + h
                + " sar=" + sarNum + "/" + sarDen + " output=" + describeOutput(videoOutput));
        if (w > 0 && h > 0) {
            publishVideoSize(w, h, sarNum, sarDen);
        } else {
            // VLC 3.7.8 reports 0x0 here in this binding; fall back to the current video track.
            probeVideoSize();
        }
        applyWindowSize();
    }

    /** Read decoded geometry from VLC's current video track and publish it to media3. */
    private void probeVideoSize() {
        try {
            org.videolan.libvlc.interfaces.IMedia.VideoTrack track = vlc.getCurrentVideoTrack();
            if (track != null && track.width > 0 && track.height > 0) {
                publishVideoSize(track.width, track.height, track.sarNum, track.sarDen);
            }
        } catch (Throwable error) {
            Log.w(TAG, "probeVideoSize failed", error);
        }
    }

    private void publishVideoSize(int w, int h, int sarNum, int sarDen) {
        float sar = sarDen > 0 && sarNum > 0 ? (float) sarNum / sarDen : 1f;
        int pixelWidth = Math.round(w * sar);
        VideoSize size = new VideoSize(pixelWidth, h);
        if (!size.equals(videoSize)) {
            videoSize = size;
            publishedVideoSize = size;
            Log.d(TAG, "publishVideoSize " + pixelWidth + "x" + h + " sar=" + sarNum + "/" + sarDen);
            invalidateState();
            // The surface is attached asynchronously; re-check its layout after the
            // video size lands so a stale narrow content frame gets corrected even
            // if no further layout change event arrives.
            new android.os.Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (videoOutput != null) applyWindowSize();
            }, 150);
        }
    }

    /**
     * Publish the resolution declared by the m3u8 STREAM-INF line.
     *
     * <p>When VLC plays the local proxy URL it reports {@code video=0x0 visible=0x0}, so
     * the app never learns the real size: the resolution label stays empty and
     * PlayerView falls back to the container ratio. The playlist already knows it.
     * A real VLC report still wins later via {@link #publishVideoSize}.
     */
    private void applyPlaylistVideoSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        VideoSize size = new VideoSize(width, height);
        if (size.equals(publishedVideoSize)) return;
        publishedVideoSize = size;
        Log.d(TAG, "playlistVideoSize " + width + "x" + height);
        invalidateState();
        // The output is attached asynchronously after this point; re-check the frame
        // geometry once it exists instead of waiting for a layout event.
        new android.os.Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (videoOutput != null) applyWindowSize();
        }, 300);
    }

    /**
     * Tell VLC the real pixel size of the current output surface.
     *
     * <p>The media3-ui fork's AspectRatioFrameLayout can cache a stale or wrong
     * oriAspectRatio (its setAspectRatio() skips updates when the transient
     * resize-mode value happens to equal the incoming ratio). When that happens
     * the content frame - and hence the SurfaceView - gets laid out much narrower
     * than the view, VLC renders into that narrow window and the picture appears
     * shrunk in the middle with black bars. Guard against it: if the surface is
     * far narrower than the aspect ratio implied by the real video size, re-push
     * the correct ratio into the content frame and skip feeding VLC the bad size.
     */
    private void applyWindowSize() {
        if (videoOutput == null) return;
        int[] size = outputSize(videoOutput);
        if (size == null || size[0] <= 0 || size[1] <= 0) return;
        // Take the content-frame geometry over from the fork in FIT mode. Its cached
        // oriAspectRatio can be stuck at a stale value (seen: 0.75, i.e. a 453x605
        // frame centred in a 1080x605 view) and setAspectRatio() refuses to repair it
        // because the incoming ratio equals the field it compares against.
        if (enforceContentSize()) return; // a relayout is pending; this runs again
        if (isAbnormalNarrow(size[0], size[1])) {
            Log.d(TAG, "applyWindowSize skip abnormal narrow " + size[0] + "x" + size[1]
                    + " videoSize=" + publishedVideoSize.width + "x" + publishedVideoSize.height);
            restoreContentAspect();
            return;
        }
        try {
            vlc.getVLCVout().setWindowSize(size[0], size[1]);
            Log.d(TAG, "setWindowSize " + size[0] + "x" + size[1]);
        } catch (Throwable error) {
            Log.w(TAG, "setWindowSize failed", error);
        }
    }

    private long lastEnforceMs;

    /**
     * Lay the content frame out to the video aspect ourselves, the way ExoPlayer's
     * renderer drives PlayerView: the frame gets exactly the size implied by
     * VideoSize, so the SurfaceView - and therefore VLC's window - always matches the
     * picture. Explicit layout params are used instead of {@code setAspectRatio()}
     * because they decide the measure specs: onMeasure() then computes
     * viewAspect == videoAspect and returns without touching its cached fields, so a
     * polluted oriAspectRatio can no longer affect the result.
     *
     * <p>Only FIT ("原始") is taken over; 4:3 / 16:9 / fill / crop are the user's
     * explicit choice and the fork already lays those out.
     *
     * @return true when a relayout was requested (the caller should stop here)
     */
    private boolean enforceContentSize() {
        if (!(videoOutput instanceof View view)) return false;
        androidx.media3.ui.AspectRatioFrameLayout frame = findContentFrame(view);
        if (frame == null) return false;
        if (frame.getResizeMode() != androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT) return false;
        int videoWidth = publishedVideoSize.width;
        int videoHeight = publishedVideoSize.height;
        if (videoWidth <= 0 || videoHeight <= 0) return false; // nothing to enforce against
        android.view.ViewParent parent = frame.getParent();
        if (!(parent instanceof View container)) return false;
        int containerWidth = container.getWidth();
        int containerHeight = container.getHeight();
        if (containerWidth <= 0 || containerHeight <= 0) return false;
        float ratio = (float) videoWidth / videoHeight;
        int width;
        int height;
        // A 16:9 video in a 1080x605 view differs by 0.4%; snapping to the container
        // avoids a 2px sliver of black on each side. Anything further off (e.g. a
        // 2.35:1 source) is letterboxed as usual.
        if (Math.abs(((float) containerWidth / containerHeight) / ratio - 1f) <= 0.01f) {
            width = containerWidth;
            height = containerHeight;
        } else {
            width = Math.min(containerWidth, Math.round(containerHeight * ratio));
            height = Math.round(width / ratio);
        }
        if (width <= 0 || height <= 0) return false;
        android.view.ViewGroup.LayoutParams params = frame.getLayoutParams();
        if (params == null) return false;
        boolean layoutMatches = params.width == width && params.height == height;
        boolean sizeMatches = frame.getWidth() == width && frame.getHeight() == height;
        if (layoutMatches && sizeMatches) return false;
        // Guard against a fight with PlayerView re-applying match_parent on attach:
        // never request more than one relayout per 200ms.
        long now = System.currentTimeMillis();
        if (now - lastEnforceMs < 200) return false;
        lastEnforceMs = now;
        if (!layoutMatches) {
            params.width = width;
            params.height = height;
            frame.setLayoutParams(params);
            Log.d(TAG, "enforceContentSize " + width + "x" + height + " ratio=" + ratio
                    + " videoSize=" + videoWidth + "x" + videoHeight);
            return true;
        }
        // Layout params are right but the frame was still measured with the fork's
        // stale cached ratio: nudge the aspect so its "equal value" check passes.
        frame.setAspectRatio(ratio + 0.01f);
        frame.setAspectRatio(ratio);
        frame.requestLayout();
        Log.d(TAG, "enforceContentSize nudge " + frame.getWidth() + "x" + frame.getHeight()
                + " -> " + width + "x" + height + " ratio=" + ratio);
        return true;
    }

    /**
     * True when the surface/content width is far below its parent container width.
     * Deliberately does NOT depend on videoSize: on some sources VLC reports 0x0
     * and getCurrentVideoTrack() returns null, so videoSize stays UNKNOWN while
     * the content frame still gets laid out 481px wide inside a 1080px view.
     * A genuine portrait video (reported ratio < 1) is exempt.
     */
    private boolean isAbnormalNarrow(int surfaceWidth, int surfaceHeight) {
        if (surfaceHeight <= 0 || !(videoOutput instanceof View view)) return false;
        // Only auto-correct FIT ("原始"). The user may deliberately pick 4:3 / 16:9 /
        // fill / crop, which legitimately change the frame size - don't fight those.
        androidx.media3.ui.AspectRatioFrameLayout frame = findContentFrame(view);
        if (frame == null || frame.getResizeMode() != androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT) return false;
        // Use the widest ancestor (the PlayerView, ~1080) as reference - NOT the
        // direct parent, which is the content frame itself and may already be
        // shrunk to 453. Comparing against that gives 453 < 453*0.7 = false.
        int containerWidth = 0;
        android.view.ViewParent cursor = view.getParent();
        while (cursor != null) {
            if (cursor instanceof android.view.ViewGroup group && group.getWidth() > containerWidth) {
                containerWidth = group.getWidth();
            }
            cursor = cursor.getParent();
        }
        if (containerWidth <= 0) return false;
        // Portrait source: a narrow frame is correct, don't fight it.
        if (publishedVideoSize.width > 0 && publishedVideoSize.height > 0
                && publishedVideoSize.width < publishedVideoSize.height) return false;
        return surfaceWidth < containerWidth * 0.7f;
    }

    private static androidx.media3.ui.AspectRatioFrameLayout findContentFrame(View view) {
        android.view.ViewParent cursor = view.getParent();
        while (cursor != null) {
            if (cursor instanceof androidx.media3.ui.AspectRatioFrameLayout found) return found;
            cursor = cursor.getParent();
        }
        return null;
    }

    /**
     * Force the media3-ui content frame back to the decoded video aspect ratio.
     * setAspectRatio() in the fork ignores a value equal to its cached field, so
     * nudge it to a different value first to guarantee the requestLayout path runs.
     */
    private long lastRestoreAspectMs;

    private void restoreContentAspect() {
        if (!(videoOutput instanceof View view)) return;
        androidx.media3.ui.AspectRatioFrameLayout frame = findContentFrame(view);
        if (frame == null) return;
        // Throttle: setAspectRatio triggers requestLayout -> surface resize -> this
        // callback again; without a guard that would loop.
        long now = System.currentTimeMillis();
        if (now - lastRestoreAspectMs < 500) return;
        lastRestoreAspectMs = now;
        float ratio = publishedVideoSize.width > 0 && publishedVideoSize.height > 0
                ? (float) publishedVideoSize.width / publishedVideoSize.height : 0f;
        if (ratio <= 0) {
            // videoSize unknown on this source; fall back to the container ratio,
            // which is the geometry the video is supposed to fill.
            android.view.ViewGroup group = frame.getParent() instanceof android.view.ViewGroup g ? g : null;
            if (group != null && group.getHeight() > 0 && group.getWidth() > 0) {
                ratio = (float) group.getWidth() / group.getHeight();
            }
        }
        if (ratio <= 0) return;
        // Nudge off then back: setAspectRatio() in the fork ignores a value equal
        // to its cached field, so the first call guarantees the update path runs.
        frame.setAspectRatio(ratio + 0.01f);
        frame.setAspectRatio(ratio);
        frame.requestLayout();
        Log.d(TAG, "restoreContentAspect ratio=" + ratio + " videoSize=" + videoSize.width + "x" + videoSize.height);
    }

    private static int[] outputSize(Object output) {
        if (output instanceof SurfaceView surfaceView)
            return new int[]{surfaceView.getWidth(), surfaceView.getHeight()};
        if (output instanceof TextureView textureView)
            return new int[]{textureView.getWidth(), textureView.getHeight()};
        if (output instanceof SurfaceHolder holder) {
            android.graphics.Rect frame = holder.getSurfaceFrame();
            return new int[]{frame.width(), frame.height()};
        }
        return null;
    }

    private static String describeOutput(Object output) {
        int[] size = outputSize(output);
        String cls = output == null ? "null" : output.getClass().getSimpleName();
        return cls + (size == null ? "" : " " + size[0] + "x" + size[1]);
    }

    private final View.OnLayoutChangeListener layoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (r - l != or - ol || b - t != ob - ot) {
            Log.d(TAG, "output resized " + describeOutput(videoOutput));
            applyWindowSize();
        }
    };

    private void clearOutput() {
        try {
            IVLCVout vout = vlc.getVLCVout();
            if (vout.areViewsAttached()) vout.detachViews();
        } catch (Throwable ignored) {
        }
    }

    private void clearVideoOutput() {
        if (videoOutput instanceof View view) view.removeOnLayoutChangeListener(layoutListener);
        clearOutput();
        videoOutput = null;
    }

    /**
     * Build the media3 track list from VLC's track descriptions. This fork encodes the
     * track type in the TrackGroup id ("vlc:<type>:<id>") so group.getType() resolves
     * correctly; Format.id is "<type>:<id>" which the UI stores as Track.playerId and
     * is later parsed back by VlcPlayerEngine.setTrack().
     */
    private void refreshTracks() {
        try {
            // Native info and playlist-declared info stay separate: VLC does list the
            // tracks of a local proxy URL but reports an empty codec for them, so the
            // playlist entry is used as a per-track fallback instead of being merged
            // into (and hidden behind) the native one.
            VlcTrackCatalog nativeCatalog = collectVlcTrackInfo();
            List<Tracks.Group> groups = new ArrayList<>();
            appendTracks(groups, C.TRACK_TYPE_VIDEO, vlc.getVideoTracks(), vlc.getVideoTrack(), nativeCatalog);
            appendTracks(groups, C.TRACK_TYPE_AUDIO, vlc.getAudioTracks(), vlc.getAudioTrack(), nativeCatalog);
            appendTracks(groups, C.TRACK_TYPE_TEXT, vlc.getSpuTracks(), vlc.getSpuTrack(), nativeCatalog);
            currentTracks = groups.isEmpty() ? Tracks.EMPTY : new Tracks(groups);
        } catch (Throwable error) {
            currentTracks = Tracks.EMPTY;
        }
        invalidateState();
    }

    /**
     * MediaPlayer.TrackDescription only carries id/name. The real codec lives on the
     * underlying Media's IMedia.Track, so read it here and keep a copy before the
     * Media object can be released on source switches.
     */
    private VlcTrackCatalog collectVlcTrackInfo() {
        return collectVlcTrackInfo(vlc.getMedia());
    }

    private static VlcTrackCatalog collectVlcTrackInfo(IMedia media) {
        VlcTrackCatalog catalog = new VlcTrackCatalog();
        try {
            if (media == null) return catalog;
            int count = media.getTrackCount();
            for (int i = 0; i < count; i++) {
                IMedia.Track track = media.getTrack(i);
                if (track == null) continue;
                int type = media3TrackType(track.type);
                if (type == C.TRACK_TYPE_UNKNOWN) continue;
                VlcTrackInfo info = new VlcTrackInfo(track.codec, track.originalCodec, track.fourcc, track.description);
                catalog.byId.put(trackKey(type, track.id), info);
                catalog.byType.computeIfAbsent(type, ignored -> new ArrayList<>()).add(info);
            }
        } catch (Throwable ignored) {
            // Codec info is best effort; unknown MIME is still better than no track list.
        }
        return catalog;
    }

    /**
     * Turn the m3u8 codec strings (avc1.64001f, mp4a.40.2, ...) into a media3 track catalog.
     * VLC cannot report these for the local proxy URL, so the playlist is the only source.
     */
    private static VlcTrackCatalog catalogFromMediaInfo(VlcHlsProxy.MediaInfo info) {
        VlcTrackCatalog catalog = new VlcTrackCatalog();
        if (info == null || info.isEmpty()) return catalog;
        appendPlaylistTrack(catalog, C.TRACK_TYPE_VIDEO, info.videoCodec);
        appendPlaylistTrack(catalog, C.TRACK_TYPE_AUDIO, info.audioCodec);
        return catalog;
    }

    private static void appendPlaylistTrack(VlcTrackCatalog catalog, int type, String codec) {
        if (TextUtils.isEmpty(codec)) return;
        if (TextUtils.isEmpty(hlsCodecMime(codec))) return;
        catalog.byType.computeIfAbsent(type, ignored -> new ArrayList<>())
                .add(new VlcTrackInfo(codec, codec, 0, null));
    }

    private static String hlsCodecMime(String codec) {
        if (TextUtils.isEmpty(codec)) return null;
        String value = codec.trim().toLowerCase(Locale.US);
        if (containsAny(value, "dvh1", "dvhe", "dolby-vision")) return MimeTypes.VIDEO_DOLBY_VISION;
        if (containsAny(value, "hvc1", "hev1", "hevc", "h265")) return MimeTypes.VIDEO_H265;
        if (containsAny(value, "avc1", "avc3", "h264")) return MimeTypes.VIDEO_H264;
        if (containsAny(value, "av01", "av1")) return MimeTypes.VIDEO_AV1;
        if (containsAny(value, "vp09", "vp9")) return MimeTypes.VIDEO_VP9;
        if (containsAny(value, "vp08", "vp8")) return MimeTypes.VIDEO_VP8;
        if (containsAny(value, "mp4v")) return "video/mp4v-es";
        if (containsAny(value, "mp4a", "aac")) return MimeTypes.AUDIO_AAC;
        if (containsAny(value, "ec-3", "eac3", "e-ac3")) return MimeTypes.AUDIO_E_AC3;
        if (containsAny(value, "ac-3", "ac3")) return MimeTypes.AUDIO_AC3;
        if (containsAny(value, "dts")) return MimeTypes.AUDIO_DTS;
        if (containsAny(value, "mp3", "mpga")) return "audio/mpeg";
        if (containsAny(value, "opus")) return MimeTypes.AUDIO_OPUS;
        if (containsAny(value, "vorbis")) return MimeTypes.AUDIO_VORBIS;
        if (containsAny(value, "flac")) return MimeTypes.AUDIO_FLAC;
        return null;
    }

    private void appendTracks(List<Tracks.Group> groups, int type,
                              MediaPlayer.TrackDescription[] tracks, int selectedId,
                              VlcTrackCatalog nativeCatalog) {
        if (tracks == null) return;
        List<VlcTrackInfo> nativeOrdered = nativeCatalog.byType.get(type);
        List<VlcTrackInfo> declaredOrdered = trackCatalog.byType.get(type);
        int ordinal = 0;
        for (MediaPlayer.TrackDescription track : tracks) {
            VlcTrackInfo info = nativeCatalog.byId.get(trackKey(type, track.id));
            if (info == null && track.id >= 0) info = pick(nativeOrdered, ordinal);
            // Playing the local proxy URL leaves the native codec empty, which used to
            // surface as audio/x-unknown in the capability dialog. Fall back to the
            // codec string the m3u8 declared for this stream.
            if (track.id >= 0 && mimeForCodec(type, info) == null) {
                VlcTrackInfo declared = pick(declaredOrdered, ordinal);
                if (declared != null) info = declared;
            }
            // Neither the m3u8 (no CODECS=) nor libvlc (empty audio track) knows the
            // audio codec; the PMT of the segments being played does.
            if (track.id >= 0 && type == C.TRACK_TYPE_AUDIO && mimeForCodec(type, info) == null) {
                String sniffed = hlsProxy.sniffedAudioCodec();
                if (!TextUtils.isEmpty(sniffed)) info = new VlcTrackInfo(sniffed, sniffed, 0, null);
            }
            if (track.id >= 0) ordinal++;
            Format.Builder builder = new Format.Builder()
                    .setId(type + ":" + track.id)
                    .setLabel(track.name);
            // VLC's "Disable" entry is a UI action, not a media track. Leaving a fake
            // x-unknown MIME on it pollutes the capability dialog with red boxes.
            if (track.id >= 0) {
                String mime = mimeForCodec(type, info);
                if (TextUtils.isEmpty(mime)) mime = fallbackMime(type);
                builder.setSampleMimeType(mime);
                String codecs = info == null ? null : info.codecLabel();
                if (!TextUtils.isEmpty(codecs)) builder.setCodecs(codecs);
                // Keep this: it is the only way to tell whether VLC reported a codec for
                // the local proxy URL or whether the playlist fallback had to fill it in.
                Log.d(TAG, "track " + type + ":" + track.id + " name=" + track.name
                        + " mime=" + mime + " info=" + (info == null ? "null" : info.searchText().trim()));
            }
            Format format = builder.build();
            TrackGroup group = new TrackGroup("vlc:" + type + ":" + track.id, format);
            boolean selected = track.id == selectedId;
            groups.add(new Tracks.Group(group, false, new int[]{C.FORMAT_HANDLED}, new boolean[]{selected}));
        }
    }

    private static VlcTrackInfo pick(List<VlcTrackInfo> list, int index) {
        return list != null && index >= 0 && index < list.size() ? list.get(index) : null;
    }

    private static int media3TrackType(int vlcType) {
        if (vlcType == IMedia.Track.Type.Video) return C.TRACK_TYPE_VIDEO;
        if (vlcType == IMedia.Track.Type.Audio) return C.TRACK_TYPE_AUDIO;
        if (vlcType == IMedia.Track.Type.Text) return C.TRACK_TYPE_TEXT;
        return C.TRACK_TYPE_UNKNOWN;
    }

    private static String trackKey(int type, int id) {
        return type + ":" + id;
    }

    private static String fallbackMime(int type) {
        return type == C.TRACK_TYPE_VIDEO ? MimeTypes.VIDEO_UNKNOWN
                : type == C.TRACK_TYPE_AUDIO ? MimeTypes.AUDIO_UNKNOWN
                : MimeTypes.TEXT_UNKNOWN;
    }

    private static String mimeForCodec(int type, VlcTrackInfo info) {
        if (info == null) return null;
        String value = info.searchText().toLowerCase(Locale.US);
        if (TextUtils.isEmpty(value)) return null;
        if (type == C.TRACK_TYPE_VIDEO) {
            if (containsAny(value, "dvh1", "dvhe", "dolby vision", "dolby-vision")) return MimeTypes.VIDEO_DOLBY_VISION;
            if (containsAny(value, "hvc1", "hev1", "hevc", "h265")) return MimeTypes.VIDEO_H265;
            if (containsAny(value, "avc1", "avc3", "h264", "x264")) return MimeTypes.VIDEO_H264;
            if (containsAny(value, "av01", "av1")) return MimeTypes.VIDEO_AV1;
            if (containsAny(value, "vp09", "vp9")) return MimeTypes.VIDEO_VP9;
            if (containsAny(value, "vp08", "vp8")) return MimeTypes.VIDEO_VP8;
            if (containsAny(value, "mp4v", "mpeg4", "mpeg-4 visual", "divx", "xvid")) return "video/mp4v-es";
            if (containsAny(value, "mp2v", "mpeg2", "mpeg-2")) return MimeTypes.VIDEO_MPEG2;
            if (containsAny(value, "h263", "s263")) return MimeTypes.VIDEO_H263;
        } else if (type == C.TRACK_TYPE_AUDIO) {
            if (containsAny(value, "ec-3", "eac3", "e-ac3")) return MimeTypes.AUDIO_E_AC3;
            if (containsAny(value, "ac-3", "ac3", "a52")) return MimeTypes.AUDIO_AC3;
            // ADTS is an AAC transport stream. Match AAC/ADTS before "dts", otherwise
            // the substring check contains("dts") also matches "adts" and mislabels
            // AAC as audio/vnd.dts, producing a false "no system decoder" red box.
            if (containsAny(value, "mp4a", "aac", "adts")) return MimeTypes.AUDIO_AAC;
            if (containsAny(value, "dts-hd", "dts hd", "dtsx", "dts:x")) return MimeTypes.AUDIO_DTS_HD;
            if (containsAny(value, "dts")) return MimeTypes.AUDIO_DTS;
            if (containsAny(value, "mp3", "mpga")) return "audio/mpeg";
            if (containsAny(value, "opus")) return MimeTypes.AUDIO_OPUS;
            if (containsAny(value, "vorbis")) return MimeTypes.AUDIO_VORBIS;
            if (containsAny(value, "flac")) return MimeTypes.AUDIO_FLAC;
            if (containsAny(value, "alac")) return MimeTypes.AUDIO_ALAC;
            if (containsAny(value, "samr", "amr")) return MimeTypes.AUDIO_AMR_NB;
        } else if (type == C.TRACK_TYPE_TEXT) {
            if (containsAny(value, "webvtt", "vtt")) return MimeTypes.TEXT_VTT;
        }
        return null;
    }

    private static boolean containsAny(String value, String... candidates) {
        for (String candidate : candidates) {
            if (!TextUtils.isEmpty(candidate) && value.contains(candidate)) return true;
        }
        return false;
    }

    private static String fourccToString(int fourcc) {
        if (fourcc <= 0) return "";
        char[] chars = new char[]{
                (char) (fourcc & 0xFF),
                (char) ((fourcc >> 8) & 0xFF),
                (char) ((fourcc >> 16) & 0xFF),
                (char) ((fourcc >> 24) & 0xFF)
        };
        for (char c : chars) if (c < 0x20 || c > 0x7E) return "";
        return new String(chars);
    }

    private static final class VlcTrackCatalog {
        final Map<String, VlcTrackInfo> byId = new HashMap<>();
        final Map<Integer, List<VlcTrackInfo>> byType = new HashMap<>();
    }

    private static final class VlcTrackInfo {
        final String codec;
        final String originalCodec;
        final int fourcc;
        final String description;

        VlcTrackInfo(String codec, String originalCodec, int fourcc, String description) {
            this.codec = codec;
            this.originalCodec = originalCodec;
            this.fourcc = fourcc;
            this.description = description;
        }

        String codecLabel() {
            String fourccText = fourccToString(fourcc);
            if (!TextUtils.isEmpty(originalCodec) && !"unknown".equalsIgnoreCase(originalCodec)) return originalCodec;
            if (!TextUtils.isEmpty(fourccText) && !"unknown".equalsIgnoreCase(fourccText)) return fourccText;
            if (!TextUtils.isEmpty(codec) && !"unknown".equalsIgnoreCase(codec)) return codec;
            return description;
        }

        String searchText() {
            StringBuilder builder = new StringBuilder();
            appendText(builder, codec);
            appendText(builder, originalCodec);
            appendText(builder, fourccToString(fourcc));
            appendText(builder, description);
            return builder.toString();
        }

        private static void appendText(StringBuilder builder, String value) {
            if (!TextUtils.isEmpty(value)) builder.append(' ').append(value);
        }
    }

    /** Select a VLC track by its native id. type is a media3 C.TRACK_TYPE_* value. */
    void selectTrack(int type, int trackId) {
        switch (type) {
            case C.TRACK_TYPE_VIDEO -> vlc.setVideoTrack(trackId);
            case C.TRACK_TYPE_AUDIO -> vlc.setAudioTrack(trackId);
            case C.TRACK_TYPE_TEXT -> vlc.setSpuTrack(trackId);
            default -> {
            }
        }
        refreshTracks();
    }

    void resetTrack() {
        int video = firstTrackId(vlc.getVideoTracks());
        int audio = firstTrackId(vlc.getAudioTracks());
        if (video >= 0) vlc.setVideoTrack(video);
        if (audio >= 0) vlc.setAudioTrack(audio);
        vlc.setSpuTrack(-1);
        refreshTracks();
    }

    private static int firstTrackId(MediaPlayer.TrackDescription[] tracks) {
        return tracks != null && tracks.length > 0 ? tracks[0].id : -1;
    }

    @Override
    protected ListenableFuture<?> handleSetMediaItems(List<MediaItem> mediaItems, int startIndex, long startPositionMs) {
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(0);
        openGeneration++; // 让尚未完成的明文代理探测失效
        pendingSeekMs = startPositionMs > 0 ? startPositionMs : C.TIME_UNSET;
        playbackState = Player.STATE_IDLE;
        loading = false;
        prepared = false;
        playerError = null;
        currentTracks = Tracks.EMPTY;
        trackCatalog = new VlcTrackCatalog();
        videoSize = VideoSize.UNKNOWN;
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleAddMediaItems(int index, List<MediaItem> mediaItems) {
        if (mediaItem == null && !mediaItems.isEmpty()) mediaItem = mediaItems.get(0);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleReplaceMediaItems(int fromIndex, int toIndex, List<MediaItem> mediaItems) {
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(0);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleRemoveMediaItems(int fromIndex, int toIndex) {
        mediaItem = null;
        playbackState = Player.STATE_IDLE;
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handlePrepare() {
        openCurrent();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetPlayWhenReady(boolean playWhenReady) {
        this.playWhenReady = playWhenReady;
        if (prepared) {
            if (playWhenReady) vlc.play();
            else vlc.pause();
        }
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleStop() {
        stopInternal();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleRelease() {
        openGeneration++;
        stopInternal();
        clearOutput();
        hlsProxy.release();
        fileProxy.release();
        vlc.setEventListener(null);
        vlc.release();
        libVLC.release();
        return Futures.immediateVoidFuture();
    }

    private void stopInternal() {
        try {
            vlc.stop();
        } catch (Throwable ignored) {
        }
        releaseMedia();
        prepared = false;
        loading = false;
        playbackState = Player.STATE_IDLE;
        currentTracks = Tracks.EMPTY;
        trackCatalog = new VlcTrackCatalog();
        videoSize = VideoSize.UNKNOWN;
        invalidateState();
    }

    @Override
    protected ListenableFuture<?> handleSetRepeatMode(int repeatMode) {
        repeatOne = repeatMode == Player.REPEAT_MODE_ONE;
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSeek(int mediaItemIndex, long positionMs, int seekCommand) {
        if (positionMs == C.TIME_UNSET) positionMs = 0;
        pendingSeekMs = positionMs;
        if (prepared) vlc.setTime(positionMs, false);
        invalidateState();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetPlaybackParameters(PlaybackParameters playbackParameters) {
        this.playbackParameters = playbackParameters;
        vlc.setRate(playbackParameters.speed);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetVolume(float volume, int volumeOperationType) {
        this.volume = volume;
        vlc.setVolume(Math.round(volume * 100));
        invalidateState();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetVideoOutput(Object videoOutput) {
        this.videoOutput = videoOutput;
        attachOutput();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleClearVideoOutput(@Nullable Object videoOutput) {
        if (videoOutput == null || videoOutput == this.videoOutput) clearVideoOutput();
        return Futures.immediateVoidFuture();
    }

    @Override
    public void onEvent(MediaPlayer.Event event) {
        switch (event.type) {
            case MediaPlayer.Event.Opening -> {
                loading = true;
                playbackState = Player.STATE_BUFFERING;
                invalidateState();
            }
            case MediaPlayer.Event.Buffering -> {
                loading = event.getBuffering() < 100;
                invalidateState();
            }
            case MediaPlayer.Event.Playing -> {
                prepared = true;
                loading = false;
                playbackState = Player.STATE_READY;
                vlc.setRate(playbackParameters.speed);
                vlc.setVolume(Math.round(volume * 100));
                if (pendingSeekMs != C.TIME_UNSET) {
                    vlc.setTime(pendingSeekMs, false);
                    pendingSeekMs = C.TIME_UNSET;
                }
                refreshTracks();
                probeVideoSize();
                invalidateState();
            }
            case MediaPlayer.Event.Paused -> {
                playbackState = Player.STATE_READY;
                invalidateState();
            }
            case MediaPlayer.Event.Stopped -> {
                playbackState = Player.STATE_IDLE;
                invalidateState();
            }
            case MediaPlayer.Event.EndReached -> {
                playbackState = Player.STATE_ENDED;
                invalidateState();
            }
            case MediaPlayer.Event.EncounteredError -> {
                playerError = new PlaybackException("VLC playback error", null,
                        PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
                loading = false;
                playbackState = Player.STATE_IDLE;
                invalidateState();
            }
            case MediaPlayer.Event.Vout -> {
                // Vout is created asynchronously after play(); attach here if the surface
                // arrived earlier, otherwise the first frames render at the wrong size.
                if (videoOutput != null && !vlc.getVLCVout().areViewsAttached()) attachOutput();
                probeVideoSize();
                newlyRenderedFirstFrame = true;
                invalidateState();
            }
            case MediaPlayer.Event.LengthChanged, MediaPlayer.Event.TimeChanged -> {
                // 边播边预加载：进度变化时让两个代理提前抓未看的内容（由 VLC 的预加载设置控制开关）
                if (event.type == MediaPlayer.Event.TimeChanged) {
                    long pos = positionMs();
                    hlsProxy.preloadAround(pos);
                    fileProxy.preloadAround(pos, durationMs());
                }
                invalidateState();
            }
            case MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected, MediaPlayer.Event.ESDeleted -> {
                refreshTracks();
                probeVideoSize();
            }
            default -> {
            }
        }
    }
}
