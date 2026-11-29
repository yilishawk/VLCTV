package com.fongmi.android.tv.player.engine;

/**
 * 从 MPEG-TS 分片里读出音频编码。
 *
 * <p>libvlc 在这个构建里播放本地代理地址时，音频轨的 {@code IMedia.Track} 全为空
 * （视频轨反而正常给出 "H264 - MPEG-4 AVC"），HLS 的 master 又常常只写
 * {@code RESOLUTION=} 不写 {@code CODECS=}，两条路都拿不到音轨编码，界面只能显示
 * audio/x-unknown。代理本来就要完整下载每个分片，顺手解析 PAT/PMT 就能拿到真实的
 * stream_type，这是唯一不靠猜的来源。
 *
 * <p>只做最小解析：不拼分片、不处理跨包的 PSI 分段（真实 PMT 都远小于 184 字节），
 * 找不到就返回 null，绝不猜。
 */
final class VlcTsProbe {

    private static final int PACKET_SIZE = 188;
    private static final int SYNC_BYTE = 0x47;

    private VlcTsProbe() {
    }

    /**
     * @return HLS 风格编码串（mp4a.40.2 / ac-3 / ec-3 / mp3 / dts），认不出返回 null。
     */
    static String audioCodec(byte[] data) {
        if (data == null || data.length < PACKET_SIZE * 2) return null;
        int offset = findSync(data);
        if (offset < 0) return null;
        int pmtPid = -1;
        // 先找 PAT 拿到 PMT 的 PID，再找 PMT 的音频流。两趟足够：PAT 总是在最前面。
        for (int i = offset; i + PACKET_SIZE <= data.length; i += PACKET_SIZE) {
            if ((data[i] & 0xFF) != SYNC_BYTE) continue;
            int pid = ((data[i + 1] & 0x1F) << 8) | (data[i + 2] & 0xFF);
            if (pid != 0) continue;
            byte[] section = psiSection(data, i);
            if (section == null || section.length < 8 || (section[0] & 0xFF) != 0x00) continue;
            pmtPid = firstProgramPid(section);
            break;
        }
        if (pmtPid < 0) return null;
        for (int i = offset; i + PACKET_SIZE <= data.length; i += PACKET_SIZE) {
            if ((data[i] & 0xFF) != SYNC_BYTE) continue;
            int pid = ((data[i + 1] & 0x1F) << 8) | (data[i + 2] & 0xFF);
            if (pid != pmtPid) continue;
            byte[] section = psiSection(data, i);
            if (section == null || section.length < 12 || (section[0] & 0xFF) != 0x02) continue;
            return audioCodecFromPmt(section);
        }
        return null;
    }

    /** 找第一个 188 字节对齐的同步字节（连续 3 个包同步才算）。 */
    private static int findSync(byte[] data) {
        for (int start = 0; start < PACKET_SIZE && start + PACKET_SIZE * 3 <= data.length; start++) {
            if ((data[start] & 0xFF) != SYNC_BYTE) continue;
            if ((data[start + PACKET_SIZE] & 0xFF) != SYNC_BYTE) continue;
            if ((data[start + PACKET_SIZE * 2] & 0xFF) != SYNC_BYTE) continue;
            return start;
        }
        return (data[0] & 0xFF) == SYNC_BYTE ? 0 : -1;
    }

    /** 取出以该包为起点、PUSI=1 的 PSI 分段（含 pointer_field）。 */
    private static byte[] psiSection(byte[] data, int packetStart) {
        int b1 = data[packetStart + 1] & 0xFF;
        if ((b1 & 0x40) == 0) return null; // 不是分段起点
        int b3 = data[packetStart + 3] & 0xFF;
        int adaptation = (b3 >> 4) & 0x03;
        if (adaptation == 0 || adaptation == 2) return null; // 无 payload
        int payload = packetStart + 4;
        if (adaptation == 3) payload += (data[packetStart + 4] & 0xFF) + 1;
        int end = packetStart + PACKET_SIZE;
        if (payload + 1 >= end) return null;
        int pointer = data[payload] & 0xFF;
        int sectionStart = payload + 1 + pointer;
        if (sectionStart + 3 > end) return null;
        int sectionLength = ((data[sectionStart + 1] & 0x0F) << 8) | (data[sectionStart + 2] & 0xFF);
        int total = 3 + sectionLength;
        if (total <= 0 || sectionStart + total > end) return null; // 跨包，放弃
        byte[] section = new byte[total];
        System.arraycopy(data, sectionStart, section, 0, total);
        return section;
    }

    /** PAT 里第一个非 NIT 节目的 PMT PID。 */
    private static int firstProgramPid(byte[] section) {
        int end = Math.min(section.length, 3 + (((section[1] & 0x0F) << 8) | (section[2] & 0xFF)) - 4);
        for (int i = 8; i + 4 <= end; i += 4) {
            int program = ((section[i] & 0xFF) << 8) | (section[i + 1] & 0xFF);
            if (program == 0) continue; // network PID
            return ((section[i + 2] & 0x1F) << 8) | (section[i + 3] & 0xFF);
        }
        return -1;
    }

    /** PMT 的 ES 循环里第一个音频流。 */
    private static String audioCodecFromPmt(byte[] section) {
        int sectionEnd = Math.min(section.length, 3 + (((section[1] & 0x0F) << 8) | (section[2] & 0xFF)));
        if (sectionEnd < 12) return null;
        int programInfoLength = ((section[10] & 0x0F) << 8) | (section[11] & 0xFF);
        int i = 12 + programInfoLength;
        while (i + 5 <= sectionEnd) {
            int streamType = section[i] & 0xFF;
            int esInfoLength = ((section[i + 3] & 0x0F) << 8) | (section[i + 4] & 0xFF);
            String codec = codecForStreamType(streamType);
            if (codec == null && streamType == 0x06) codec = codecFromDescriptors(section, i + 5, esInfoLength, sectionEnd);
            if (codec != null) return codec;
            i += 5 + esInfoLength;
        }
        return null;
    }

    /** ISO/IEC 13818-1 stream_type → HLS 风格编码串。 */
    private static String codecForStreamType(int streamType) {
        return switch (streamType) {
            case 0x0F, 0x11 -> "mp4a.40.2"; // ADTS / LATM AAC
            case 0x03, 0x04 -> "mp3";        // MPEG-1/2 audio
            case 0x81 -> "ac-3";
            case 0x87 -> "ec-3";
            case 0x82, 0x86 -> "dts";
            default -> null;
        };
    }

    /** stream_type 0x06（私有数据）时看描述符：0x6A/0x7A/0x7B/0x7C。 */
    private static String codecFromDescriptors(byte[] section, int start, int length, int limit) {
        int i = start;
        int end = Math.min(start + length, limit);
        while (i + 2 <= end) {
            int tag = section[i] & 0xFF;
            int size = section[i + 1] & 0xFF;
            String codec = switch (tag) {
                case 0x6A -> "ac-3";
                case 0x7A -> "ec-3";
                case 0x7B -> "dts";
                case 0x7C -> "mp4a.40.2";
                default -> null;
            };
            if (codec != null) return codec;
            i += 2 + size;
        }
        return null;
    }
}
