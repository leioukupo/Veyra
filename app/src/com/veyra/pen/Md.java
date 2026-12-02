package com.veyra.pen;

/**
 * Markdown helpers for the two places an AI answer shows up.
 *
 *  - toHtml()     : the pen screen (Html.fromHtml into a TextView). Headings,
 *                   emphasis, lists, tables, links and code fences are rendered;
 *                   a TextView cannot rasterize SVG, so images/SVG collapse to a
 *                   marker (the Web page renders them for real).
 *  - speakable()  : what TTS gets to read. Markup, code and SVG are stripped so
 *                   the voice never says "星号" or reads a table separator row.
 */
public final class Md {

    private Md() {}

    private static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') b.append("&lt;");
            else if (c == '>') b.append("&gt;");
            else if (c == '&') b.append("&amp;");
            else if (c == '"') b.append("&quot;");
            else b.append(c);
        }
        return b.toString();
    }

    // ---------------- pen screen ----------------

    /** Markdown -> a small HTML subset that Html.fromHtml can render. */
    public static String toHtml(String md) {
        if (md == null || md.isEmpty()) return "";
        String[] lines = md.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String t = lines[i].trim();

            if (t.startsWith("```") || t.startsWith("~~~")) {
                String fence = t.substring(0, 3);
                String lang = t.substring(3).trim().toLowerCase();
                StringBuilder code = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].trim().startsWith(fence)) {
                    code.append(lines[i]).append('\n');
                    i++;
                }
                if (i < lines.length) i++;                       // closing fence
                String body = code.toString().trim();
                if (lang.equals("svg") || body.startsWith("<svg")) {
                    out.append("<p><i>［SVG 图：笔屏不能显示，Web 页可看］</i></p>");
                } else {
                    out.append("<pre>").append(esc(body)).append("</pre>");
                }
                continue;
            }
            if (t.startsWith("<svg")) {
                while (i < lines.length && !lines[i].contains("</svg>")) i++;
                i++;
                out.append("<p><i>［SVG 图：笔屏不能显示，Web 页可看］</i></p>");
                continue;
            }
            if (t.isEmpty()) { i++; continue; }

            if (t.matches("^(-{3,}|\\*{3,}|_{3,})$")) { out.append("<p>———</p>"); i++; continue; }

            int h = 0;
            while (h < t.length() && h < 6 && t.charAt(h) == '#') h++;
            if (h > 0 && h < t.length() && t.charAt(h) == ' ') {
                String tag = "h" + Math.min(h + 2, 6);
                out.append("<").append(tag).append(">")
                   .append(inline(t.substring(h + 1).trim())).append("</").append(tag).append(">");
                i++;
                continue;
            }
            if (isTableLine(t)) {
                while (i < lines.length && isTableLine(lines[i].trim())) {
                    String row = lines[i].trim();
                    i++;
                    if (row.matches("^\\|?[-: |]+\\|?$")) continue;              // |---|---|
                    row = row.replaceAll("^\\||\\|$", "").trim();
                    out.append(inline(row.replaceAll("\\s*\\|\\s*", " · "))).append("<br>");
                }
                out.append("<br>");
                continue;
            }
            if (t.startsWith(">")) {
                out.append("<blockquote>").append(inline(t.substring(1).trim())).append("</blockquote>");
                i++;
                continue;
            }
            if (t.matches("^([-*+]|\\d+[.)])\\s+.*")) {
                out.append("<li>").append(inline(t.replaceFirst("^([-*+]|\\d+[.)])\\s+", ""))).append("</li>");
                i++;
                continue;
            }
            out.append(inline(t)).append("<br>");
            i++;
        }
        return out.toString();
    }

    private static boolean isTableLine(String t) {
        return t.startsWith("|") || (t.contains("|") && t.contains("-|-"));
    }

    /** Inline markdown, operating on already-escaped text. */
    private static String inline(String src) {
        String s = esc(src);
        s = s.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "［图片］");
        s = s.replaceAll("\\[([^\\]]+)\\]\\(([^)\\s]+)\\)", "<a href=\"$2\">$1</a>");
        s = s.replaceAll("`([^`]+)`", "<tt>$1</tt>");
        s = s.replaceAll("\\*\\*([^*]+)\\*\\*", "<b>$1</b>");
        s = s.replaceAll("__([^_]+)__", "<b>$1</b>");
        s = s.replaceAll("\\*([^\\s*][^*]*?)\\*", "<i>$1</i>");
        s = s.replaceAll("~~([^~]+)~~", "<strike>$1</strike>");
        return s;
    }

    // ---------------- TTS ----------------

    /** Markdown -> the plain text a voice should read (code/SVG/markup removed). */
    public static String speakable(String md) {
        if (md == null || md.isEmpty()) return "";
        String s = stripFences(md.replace("\r\n", "\n"));
        s = s.replaceAll("(?s)<svg.*?</svg>", " ");
        s = s.replaceAll("<[^>]+>", " ");
        s = s.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " ");
        s = s.replaceAll("\\[([^\\]]+)\\]\\(([^)]*)\\)", "$1");

        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.matches("^[-|: ]+$")) continue;                  // table rule row
            t = t.replaceAll("^#+\\s*", "");
            t = t.replaceAll("^>\\s*", "");
            t = t.replaceAll("^([-*+]|\\d+[.)])\\s+", "");
            if (t.startsWith("|") || t.contains("-|-")) {
                t = t.replaceAll("^\\||\\|$", "").replace('|', '，');
            }
            t = t.replaceAll("[*_`~]", " ").trim();
            out.append(t.replaceAll("\\s{2,}", " ")).append('\n');
        }
        return out.toString().replaceAll("[ \\t]+", " ").trim();
    }

    /** Drop ``` fenced blocks whole (a voice must not read code). */
    private static String stripFences(String s) {
        StringBuilder out = new StringBuilder();
        boolean in = false;
        for (String line : s.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("```") || t.startsWith("~~~")) {
                in = !in;
                continue;
            }
            if (!in) out.append(line).append('\n');
        }
        return out.toString();
    }
}
