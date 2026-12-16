package com.veyra.pen;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spoken form of a written answer: the numbers, dates, units and ratios a Chinese TTS either
 * reads wrong or reads differently from what is on screen.
 *
 * Only the bytes sent to the synthesizer go through here - the pen screen, the chat log and the
 * history keep the original text. Two concrete failures behind this (2026-12-17): "12/17" was
 * read as gibberish, and anything with a decimal point was worse, because the sentence splitter
 * treats '.' as end-of-sentence: "气温3.5度" reached the voice as two chunks ("气温3" + "5度").
 *
 * Wording follows what the user asked to hear: a temperature range is "零下3度到1度" (each end
 * carries its own 度), and ℃ is said as 度, not 摄氏度.
 */
public final class Speech {

    private Speech() {}

    /** pairs that mean a ratio, never a date */
    private static final String[] RATIOS = {
        "16/9", "21/9", "16/10", "4/3", "3/2", "3/4", "2/3", "1/2", "1/3", "1/4", "5/6", "7/8" };

    private static final Pattern ISO_DATE = Pattern.compile("(?<![\\d/-])(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})(?![\\d/-])");
    private static final Pattern SLASH_DATE = Pattern.compile("(?<![\\d/])(\\d{1,2})/(\\d{1,2})(?![\\d/])");
    private static final Pattern CLOCK = Pattern.compile("(?<![\\d:])(\\d{1,2}):(\\d{2})(?![\\d:])");
    private static final Pattern PERCENT = Pattern.compile("(?<![\\d.%])(\\d+(?:\\.\\d+)?)\\s*%");
    /** a temperature range gets its own unit on both ends: -3~1℃ -> 零下3度到1度 */
    private static final Pattern TEMP_RANGE = Pattern.compile(
            "([-−]?)(\\d+(?:\\.\\d+)?)\\s*[~～–—-]\\s*([-−]?)(\\d+(?:\\.\\d+)?)\\s*(℃|°C|°c|˚C|°F)");
    /** a-b / a~b between digits -> 到 (before the minus sign becomes 零下) */
    private static final Pattern RANGE = Pattern.compile("(?<=\\d)\\s*[~～–—]\\s*(?=\\d)");
    private static final Pattern RANGE_DASH = Pattern.compile("(?<=\\d)\\s+-\\s+(?=\\d)");
    private static final Pattern RANGE_UNIT = Pattern.compile(
            "(?<=\\d)-(?=\\d+\\s*(?:元|块|度|毫米|mm|cm|km|kg|米|级|个|人|万|亿|%|岁|台|件|户))");
    private static final Pattern NEGATIVE = Pattern.compile("(?<![\\d.,，。;；])-\\s*([0-9]+(?:\\.[0-9]+)?)");
    /** every dot between two digits is a decimal point, not a sentence end */
    private static final Pattern DECIMAL = Pattern.compile("(?<=\\d)\\.(?=\\d)");
    /** a tilde left between two unit words: "-8℃～-3℃" */
    private static final Pattern TAIL_RANGE = Pattern.compile("(?<=[\\d度])\\s*[~～–—]\\s*(?=(?:零下|负)?[-−]?\\d)");

    /** symbol after a number -> how to say it (longest first so MB/s wins over MB) */
    private static final Map<String, String> UNITS = new LinkedHashMap<>();
    static {
        UNITS.put("km/h", "公里每小时"); UNITS.put("m/s", "米每秒"); UNITS.put("km", "公里");
        UNITS.put("mm", "毫米");        UNITS.put("cm", "厘米");   UNITS.put("kg", "公斤");
        UNITS.put("mg", "毫克");       UNITS.put("ml", "毫升");   UNITS.put("cc", "毫升");
        UNITS.put("GB/s", "G每秒");    UNITS.put("MB/s", "兆每秒");
        UNITS.put("GB", "G");          UNITS.put("MB", "兆");     UNITS.put("KB", "K");
        UNITS.put("℃", "度");          UNITS.put("°C", "度");     UNITS.put("°c", "度");
        UNITS.put("˚C", "度");         UNITS.put("°F", "华氏度"); UNITS.put("㎡", "平方米");
        UNITS.put("m²", "平方米");
    }
    private static final Pattern UNITS_P;
    static {
        StringBuilder alt = new StringBuilder();
        for (String k : UNITS.keySet()) alt.append(alt.length() == 0 ? "" : "|").append(Pattern.quote(k));
        UNITS_P = Pattern.compile("(?<=\\d)\\s*(" + alt + ")(?![A-Za-z])");
    }

    public static String say(String in) {
        if (in == null || in.isEmpty()) return in;
        String s = in;
        // a markdown bullet is not a minus sign: "- 3 个方案" must not become "零下3个方案"
        s = s.replaceAll("(?m)^[ \t]*[-*+][ \t]+", "");   // a bullet always has a space; "-8℃" does not
        s = ISO_DATE.matcher(s).replaceAll("$1年$2月$3日");
        s = ratios(s);
        s = slashDate(s);
        s = CLOCK.matcher(s).replaceAll("$1点$2分");
        s = PERCENT.matcher(s).replaceAll("百分之$1");
        s = tempRanges(s);
        s = RANGE.matcher(s).replaceAll("到");
        s = RANGE_DASH.matcher(s).replaceAll("到");
        s = RANGE_UNIT.matcher(s).replaceAll("到");
        s = NEGATIVE.matcher(s).replaceAll("零下$1");
        s = DECIMAL.matcher(s).replaceAll("点");
        s = units(s);
        s = TAIL_RANGE.matcher(s).replaceAll("到");
        // "零下 -5℃" / "零下零下" - the writer already said it in words
        s = s.replaceAll("(零下|负)\\s*[-−]\\s*(?=[0-9])", "$1");
        s = s.replaceAll("(零下)\\s*零下", "$1");
        s = s.replace("℃", "度").replace("°C", "度").replace("°F", "华氏度");
        return s.replaceAll("[ \t]{2,}", " ").trim();
    }

    private static String tempRanges(String s) {
        Matcher m = TEMP_RANGE.matcher(s);
        StringBuffer b = new StringBuffer();
        while (m.find()) {
            String unit = "°F".equals(m.group(5)) ? "华氏度" : "度";
            String a = (m.group(1).isEmpty() ? "" : "零下") + m.group(2) + unit;
            String c = (m.group(3).isEmpty() ? "" : "零下") + m.group(4) + unit;
            m.appendReplacement(b, Matcher.quoteReplacement(a + "到" + c));
        }
        return m.appendTail(b).toString();
    }

    private static String ratios(String s) {
        for (String r : RATIOS) {
            String[] p = r.split("/");
            s = s.replaceAll("(?<![\\d/])" + r + "(?![\\d/])", p[0] + "比" + p[1]);
        }
        return s;
    }

    /** 12/17 is a day; 13/9 or 12/45 cannot be one, so they keep their slashes */
    private static String slashDate(String s) {
        Matcher m = SLASH_DATE.matcher(s);
        StringBuffer b = new StringBuffer();
        while (m.find()) {
            int a = Integer.parseInt(m.group(1)), d = Integer.parseInt(m.group(2));
            String rep = (a >= 1 && a <= 12 && d >= 1 && d <= 31)
                    ? m.group(1) + "月" + m.group(2) + "日" : m.group(0);
            m.appendReplacement(b, Matcher.quoteReplacement(rep));
        }
        return m.appendTail(b).toString();
    }

    private static String units(String s) {
        Matcher m = UNITS_P.matcher(s);
        StringBuffer b = new StringBuffer();
        while (m.find()) {
            String word = UNITS.get(m.group(1));
            m.appendReplacement(b, Matcher.quoteReplacement(word == null ? m.group(0) : word));
        }
        return m.appendTail(b).toString();
    }
}
