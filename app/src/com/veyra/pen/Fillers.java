package com.veyra.pen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * What the pen says out loud while a tool round is running.
 *
 * A turn that touches MCP costs 10-20 s and the answer text only exists after the last round, so
 * without this the pen is silent for the whole time and feels broken ("没反应"). One short line at
 * the first tool call - chosen from what is actually being called - says the same thing in 0.8 s.
 * Kept short on purpose: TtsEngine.speak() starts a new queue, so a filler that is still playing
 * when the answer begins gets cut off. Under ~10 characters that never happens.
 */
public class Fillers {

    private static final Random rnd = new Random();

    private static final String[] GENERIC = {
        "我查一下。", "稍等，我去取数据。", "这就去查。", "让我查一下再答。",
        "好，我查。", "稍等一下。", "这个我得查一下。", "先查再答。", "我去看看。",
    };
    /** second and later rounds: something is still running, keep it even shorter */
    private static final String[] DEEPER = {
        "还在查。", "再看一层。", "有点多，稍等。", "接着查。", "快好了。", "还有一步。",
    };
    private static final Map<String, String[]> BY_GROUP = new LinkedHashMap<>();
    static {
        BY_GROUP.put("memory",     new String[]{ "我想想之前的事。", "翻一下记录。", "让我回忆一下。", "查查我记过什么。" });
        BY_GROUP.put("tavily",     new String[]{ "搜一下。", "我上网查一下。", "找点资料。", "查下最新的情况。" });
        BY_GROUP.put("hefeng",     new String[]{ "看下天气。", "我查下天气和空气。", "看一下今天的气温。" });
        BY_GROUP.put("amap",       new String[]{ "查一下位置。", "看看附近有什么。", "我查下路线。" });
        BY_GROUP.put("playwright", new String[]{ "打开网页看看。", "我去页面上找。" });
        BY_GROUP.put("onessh",     new String[]{ "连上机器看看。", "我去服务器上查。" });
        BY_GROUP.put("miot",       new String[]{ "看下设备状态。", "我查一下家里的设备。" });
        BY_GROUP.put("mac",        new String[]{ "电脑上看一下。" });
        BY_GROUP.put("solidcraft", new String[]{ "我建个模型看看。" });
    }

    /**
     * "<group>-<tool>" -> group. The names handed to the model carry the configured server
     * prefix as well ("mcphub__hefeng-get_weather_now"), so cut at the first dash and then
     * drop anything before the "__" that separates server from tool.
     */
    private static String groupOf(String name) {
        if (name == null) return "";
        int i = name.indexOf('-');
        String g = i > 0 ? name.substring(0, i) : name;
        int u = g.lastIndexOf("__");
        return u >= 0 ? g.substring(u + 2) : g;
    }

    /**
     * @param toolNames tools this round is about to call
     * @param depth     0 = the first tool round of this turn
     * @param lastUsed  what was said last, so consecutive turns do not sound like a broken record
     */
    public static String pick(List<String> toolNames, int depth, String lastUsed) {
        List<String> pool = new ArrayList<>();
        if (depth > 0) pool.addAll(Arrays.asList(DEEPER));
        else {
            for (String n : (toolNames == null ? new ArrayList<String>() : toolNames)) {
                String[] g = BY_GROUP.get(groupOf(n));
                if (g != null) pool.addAll(Arrays.asList(g));
            }
            if (pool.isEmpty()) pool.addAll(Arrays.asList(GENERIC));
        }
        List<String> fresh = new ArrayList<>(pool);
        if (lastUsed != null && fresh.size() > 1) fresh.remove(lastUsed);
        return fresh.get(rnd.nextInt(fresh.size()));
    }
}
