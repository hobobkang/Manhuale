package com.kang.manhuale;
import java.net.URLDecoder;
import java.util.ArrayDeque;
import java.util.Deque;
/** Stub: path helpers + rough html-to-text length for image-book probe. */
public final class EpubParser {
    static String normalize(String p) {
        return p.replace('\\', '/').replaceAll("^/+", "");
    }
    static String resolve(String dir, String href) throws Exception {
        String h = href.split("#")[0];
        try { h = URLDecoder.decode(h, "UTF-8"); } catch (Exception ignored) {}
        String joined = normalize(dir + h);
        Deque<String> parts = new ArrayDeque<>();
        for (String part : joined.split("/")) {
            if (part.equals(".") || part.isEmpty()) continue;
            if (part.equals("..")) { if (!parts.isEmpty()) parts.pollLast(); }
            else parts.addLast(part);
        }
        StringBuilder sb = new StringBuilder();
        for (String part : parts) { if (sb.length() > 0) sb.append('/'); sb.append(part); }
        return sb.toString();
    }
    public static String htmlToText(String html) {
        return html.replaceAll("(?is)<script.*?</script>", "")
                   .replaceAll("(?is)<style.*?</style>", "")
                   .replaceAll("<[^>]+>", " ");
    }
}
