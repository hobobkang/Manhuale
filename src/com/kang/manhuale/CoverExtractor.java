package com.kang.manhuale;
/** Stub: image sniffing only. */
final class CoverExtractor {
    static boolean looksLikeImage(byte[] b) {
        if (b == null || b.length < 4) return false;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return true;
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N') return true;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return true;
        if (b[0] == 'B' && b[1] == 'M') return true;
        return b.length > 12 && b[0] == 'R' && b[1] == 'I'
                && b[8] == 'W' && b[9] == 'E';
    }
}
