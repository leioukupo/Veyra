package com.veyra.pen;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * AI client with two wire formats, picked by config (ai_api):
 *   "chat"      -> {base}/chat/completions   (SSE, choices[].delta)
 *   "responses" -> {base}/responses          (SSE, response.output_text.delta events)
 *
 * When MCP servers are configured (and mcp_enabled), their tools are advertised to the
 * model as plain function tools and the returned tool calls are executed against the
 * MCP server, feeding the result back for another round (bounded by mcp_max_calls).
 *
 * Keeps the last 20 conversation rounds (persisted).
 */
public class AiClient {

    public interface Callback {
        void onToken(String delta);   // main thread
        void onDone(String fullText); // main thread
        void onError(String message); // main thread
    }

    /** a stream that yields no text / no tool args for this long is stuck, not slow */
    private static final long STALL_MS = 90_000L;

    private static final int MAX_ROUNDS = 20;      // 40 messages
    private static final int MAX_TOOL_ROUNDS = 4;
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** one conversation item; also carries tool plumbing */
    private static final class Msg {
        String role, content;
        JSONArray toolCalls;      // assistant, chat format
        String toolCallId;        // "tool" message (chat)
        String callId, toolName;  // function_call / function_call_output (responses)
        Msg(String role, String content) { this.role = role; this.content = content; }
    }

    private static final class ToolCall {
        String id, name, arguments;
        /** streamed argument fragments; arguments arrive split across many deltas */
        final StringBuilder args = new StringBuilder();
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder().dns(VeyraDns.get())
            .connectTimeout(8, TimeUnit.SECONDS)
            // The pen lives behind NAT / a transparent proxy that silently drops idle TLS
            // (same device, same host: the hub link logs "SSLException: Read error ...
            // Software caused connection abort"). A request written into such a half-dead
            // pooled socket used to sit on 正在思考… for the whole 300 s read timeout while
            // the backend never saw a byte. So: drop idle connections before they go stale,
            // fail a stalled read, and cap the round.
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .connectionPool(new okhttp3.ConnectionPool(2, 45, TimeUnit.SECONDS))
            .build();
    /** asked to say something short when a tool round starts (CoreService speaks it on the pen) */
    public interface Filler { void onToolRound(List<String> toolNames, int depth); }
    private volatile Filler filler;
    public void setFiller(Filler f) { this.filler = f; }

    private final McpClient mcp;

    private static final List<String[]> HISTORY = new ArrayList<>();
    /**
     * Everything worth showing the user: {role, text, tag, ts} -- voice turns, web
     * turns and codex turns alike. HISTORY is replayed into the prompt, so it stays
     * short; LOG is the transcript the drawer and the web page read, and it keeps
     * far more. A hub/codex answer that the model never saw must still be readable.
     */
    private static final List<String[]> LOG = new ArrayList<>();
    private static final int MAX_LOG_MESSAGES = 200;   // 100 exchanges
    /** which pipeline the next ask() belongs to, so the transcript can say 语音/网页 */
    private volatile String nextTag = "语音";
    /** the tag of the turn currently running: runRound logs the answer, and it is a different method than ask() */
    private volatile String turnTag = "语音";
    private static final Object LOCK = new Object();
    private volatile String state = "idle";   // idle | thinking | up | down
    private Call active;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    /** tool calls of the most recent ask, for the web debug view */
    private volatile List<String> lastCalls = new ArrayList<>();
    /** set when the endpoint 400s on reasoning_effort, so we stop sending it */
    private volatile boolean reasoningBroken;

    public AiClient(Context ctx) {
        this.ctx = ctx;
        this.mcp = new McpClient(ctx);
    }

    // ---------- public ----------

    public void refresh() {
        mcp.reset();
        reasoningBroken = false;
        setState(ConfigStore.get(ctx).aiBase().isEmpty() ? "idle" : "up");
    }

    public String state() { return state; }

    /** pre-fetch the MCP tool catalog so a spoken turn never waits for it */
    public void warmupMcp() { mcp.warmup(); }

    /** tool names the last ask actually executed (empty = the model called nothing) */
    public List<String> lastToolCalls() { return lastCalls; }

    public void cancel() {
        Call c = active;
        if (c != null) { try { c.cancel(); } catch (Exception ignored) {} }
    }

    public void clearHistory() {
        Log.i("AiClient", "clearHistory called", new Throwable("who cleared the history"));
        synchronized (LOCK) { HISTORY.clear(); LOG.clear(); }
        saveHistory();
        sp().edit().remove("log").apply();
    }

    /** the whole transcript (voice + web + codex), newest last */
    public static List<String[]> staticLog() {
        synchronized (LOCK) { return new ArrayList<>(LOG); }
    }

    /** label the next ask() should be filed under: 语音 / 网页 */
    public void tagNextTurn(String tag) {
        nextTag = tag == null || tag.isEmpty() ? "语音" : tag;
    }

    /**
     * Codex rounds used to be written into this transcript. They do not belong
     * here: this drawer is the assistant conversation, and codex keeps its own
     * history on the machine (shown on the Codex page). Drop those rows once so an
     * upgraded pen does not keep showing them.
     */
    private boolean isStrayCodexRow(String[] e) {
        return e.length > 2 && e[2] != null && e[2].startsWith("codex@");
    }

    private void noteLog(String role, String text, String tag) {
        if (text == null || text.trim().isEmpty()) return;
        synchronized (LOCK) {
            LOG.add(new String[]{role, text, tag == null ? "" : tag,
                    Long.toString(System.currentTimeMillis() / 1000L)});
            while (LOG.size() > MAX_LOG_MESSAGES) LOG.remove(0);
        }
        saveLog();
    }

    public static List<String[]> staticHistory() {
        synchronized (LOCK) { return new ArrayList<>(HISTORY); }
    }

    public List<String[]> history() {
        synchronized (LOCK) { return new ArrayList<>(HISTORY); }
    }

    /** Ask the model; callbacks on the main thread. */
    public void ask(String userText, final Callback cb) { ask(userText, cb, true); }

    /**
     * @param remember keep the exchange in the conversation history. false makes it a
     *                 throwaway probe (web "AI 试问"), so testing MCP through /api/ask
     *                 cannot poison what the pen later remembers.
     */
    public void ask(String userText, final Callback cb, final boolean remember) {
        ask(userText, cb, remember, true);
    }

    /**
     * @param useContext replay the stored conversation. false asks in isolation, which is
     *                   what the web probe wants: the answer must not be dragged around by
     *                   whatever the pen heard last.
     */
    public void ask(String userText, final Callback cb, final boolean remember, final boolean useContext) {
        if (userText == null || userText.trim().isEmpty()) return;
        final String src = nextTag;
        nextTag = "语音";
        turnTag = src;
        final ConfigStore cfg = ConfigStore.get(ctx);
        final String base = Ws.http(cfg.aiBase());
        if (base.isEmpty()) {
            setState("down");
            cb.onError("AI 地址未填写（Web 设置）");
            return;
        }
        if (remember) {
            synchronized (LOCK) {
                HISTORY.add(new String[]{"user", userText});
                while (HISTORY.size() > MAX_ROUNDS * 2) HISTORY.remove(0);
            }
            saveHistory();
            noteLog("user", userText, src);
        }
        lastCalls = new ArrayList<>();
        setState("thinking");
        // the web readout is a persistent panel now: it says what the AI is doing
        // instead of appearing and disappearing between polls
        Metrics.get().setAiActivity("思考中");

        final StringBuilder full = new StringBuilder();
        final boolean[] firstToken = {false};

        // The ASR final callback that reaches ask() runs on the main thread, and fetching
        // the MCP catalog is a blocking JSON-RPC handshake: doing it here trips StrictMode's
        // NetworkOnMainThreadException, so every voice turn silently loses all MCP tools.
        fillersThisTurn = 0;
        if (cfg.memPrefetch()) MemoryPrefetch.staleAsync(ctx);
        work.execute(() -> {
            final List<McpClient.Tool> tools = new ArrayList<>();
            if (cfg.mcpEnabled()) {
                UiHub.fireAiStatus("准备 MCP 工具…");
                Metrics.get().setAiActivity("准备 MCP 工具");
                try {
                    // the first turn after a boot/install can arrive while the prefetch is still
                    // in flight; waiting ≤2 s is far cheaper than a whole extra MCP round
                    if (cfg.memPrefetch()) {
                        for (int i = 0; i < 40 && MemoryPrefetch.inFlight(); i++) {  // ≤4 s, cold start only
                            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                        }
                    }
                    List<McpClient.Tool> cat = mcp.catalog(6);
                    Metrics.get().setMcp(cat.isEmpty() ? "down" : "up", cat.size());
                    if (cfg.aiRouteTools()) {
                        List<McpClient.Tool> r = routeTools(cat, userText);
                        if (r.size() != cat.size())
                            Log.i("AiClient", "tool route: " + cat.size() + " -> " + r.size()
                                    + " tools for \"" + abbrev(userText) + "\"");
                        tools.addAll(r);
                    } else tools.addAll(cat);
                    // the boot memory is already in the prompt: offering read_memory then
                    // buys a whole round whose only purpose is to re-read what it says.
                    // search / create / update / aliases stay offered, so memory still works.
                    if (cfg.memPrefetch() && !MemoryPrefetch.text().isEmpty()) {
                        int before = tools.size();
                        for (java.util.Iterator<McpClient.Tool> it = tools.iterator(); it.hasNext(); ) {
                            McpClient.Tool x = it.next();
                            if (x.name != null && x.name.endsWith("read_memory")) it.remove();
                        }
                        if (tools.size() != before)
                            Log.i("AiClient", "read_memory withheld (long-term memory prefetched, "
                                    + MemoryPrefetch.chars() + " chars)");
                    }
                    Log.i("AiClient", "mcp tools=" + tools.size());
                } catch (Exception e) {
                    Metrics.get().setMcp("down", 0);
                    Log.w("AiClient", "mcp catalog", e);
                }
                UiHub.fireAiStatus(tools.isEmpty() ? "没有可用工具，直接提问…" : null);
            } else {
                Metrics.get().setMcp("idle", 0);
            }

            List<Msg> msgs = new ArrayList<>();
            if (useContext) {
                synchronized (LOCK) {
                    for (String[] h : HISTORY) msgs.add(new Msg(h[0], h[1]));
                }
                if (!remember) msgs.add(new Msg("user", userText));
            } else {
                // isolated probe: this turn only, but it still has to be in the request
                msgs.add(new Msg("user", userText));
            }
            runRound(base, cfg, msgs, tools, full, firstToken, System.currentTimeMillis(), 0, remember, cb);
        });
    }

    // ---------- one model round (may recurse after tool calls) ----------

    private void runRound(final String base, final ConfigStore cfg, final List<Msg> msgs,
                          final List<McpClient.Tool> tools, final StringBuilder full,
                          final boolean[] firstToken, final long t0,
                          final int depth, final boolean remember, final Callback cb) {
        Metrics.get().setAiActivity(depth == 0 ? "思考中"
                : "生成中 · 第 " + (depth + 1) + " 轮");
        final boolean responses = "responses".equals(cfg.aiApi());
        // once the tool budget is spent, stop advertising tools: otherwise the model keeps
        // calling and the answer stays empty ("AI 返回为空")
        final int callsLeft = ConfigStore.get(ctx).mcpMaxCalls() - countToolMsgs(msgs);
        final boolean canCall = depth < MAX_TOOL_ROUNDS && callsLeft > 0;
        final List<McpClient.Tool> send = canCall
                ? tools : java.util.Collections.<McpClient.Tool>emptyList();
        try {
            JSONObject body = responses
                    ? responsesBody(cfg, msgs, send)
                    : chatBody(cfg, msgs, send);

            String path = responses ? "/responses" : "/chat/completions";
            final String payload = body.toString();
            Request.Builder rb = new Request.Builder()
                    .url(base + path)
                    .post(RequestBody.create(JSON, payload));
            String key = cfg.aiKey();
            if (key != null && !key.isEmpty()) rb.header("Authorization", "Bearer " + key);

            // 「界面说在思考、后台却没收到」这个问题只有把请求真的发出去那一刻打出来才查得清
            Log.i("AiClient", "asking depth=" + depth + " " + path + " msgs=" + msgs.size()
                    + " tools=" + send.size() + " bytes=" + payload.length()
                    + " stream=" + cfg.aiStream());
            final Call c = http.newCall(rb.build());
            active = c;
            // what took long: this request, or the whole round (several rounds + tool calls)?
            // Logging only the round figure read as "the model needs 93 s" when one request
            // was 6 s and the round had run three of them plus four tools.
            final long reqT0 = System.currentTimeMillis();
            c.enqueue(new okhttp3.Callback() {
                @Override
                public void onFailure(Call call, java.io.IOException e) {
                    setState("down");
                    Metrics.get().setAiActivity(null);
                    UiHub.fireAiStatus(null);
                    main.post(() -> cb.onError("AI 请求失败: " + e.getMessage()));
                }

                @Override
                public void onResponse(Call call, Response resp) {
                    Log.i("AiClient", "response headers " + resp.code() + " in "
                            + (System.currentTimeMillis() - reqT0) + " ms (round " + depth
                            + ", 回合累计 " + (System.currentTimeMillis() - t0) + " ms)");
                    try (Response r = resp) {
                        if (!r.isSuccessful()) {
                            String err = r.body() != null ? r.body().string() : "";
                            if (!reasoningBroken && rejectsReasoning(r.code(), err)) {
                                reasoningBroken = true;
                                Log.w("AiClient", "endpoint rejects the thinking-intensity field, retrying without it");
                                runRound(base, cfg, msgs, tools, full, firstToken, t0, depth, remember, cb);
                                return;
                            }
                            setState("down");
                            Metrics.get().setAiActivity(null);
                            main.post(() -> cb.onError("AI HTTP " + r.code() + " " + abbrev(err)));
                            return;
                        }
                        String ct = r.header("Content-Type", "");
                        Accum acc = new Accum(full, firstToken, t0, cb, canCall);
                        // null -> the SSE path already fed acc as the bytes arrived
                        String data = readBody(r, ct, responses, acc);
                        if (data != null) {
                            String why = nonStreamProblem(data, ct);
                            if (why != null) {
                                setState("down");
                                Metrics.get().setAiActivity(null);
                                main.post(() -> cb.onError(why));
                                return;
                            }
                            String text = responses ? responsesText(data) : extractMessage(data);
                            if (text != null && !text.isEmpty()) {
                                Metrics.get().setAiLatency(System.currentTimeMillis() - t0);
                                full.append(text);
                                main.post(() -> cb.onToken(text));
                            }
                            acc.toolCalls.addAll(collectToolCalls(data, responses));
                        }
                        finishRound(base, cfg, msgs, tools, full, firstToken, t0, depth, remember, acc, cb);
                    } catch (Exception e) {
                        Log.w("AiClient", "resp", e);
                        setState("down");
                        Metrics.get().setAiActivity(null);
                        main.post(() -> cb.onError("AI 解析失败: " + e.getMessage()));
                    }
                }
            });
        } catch (Exception e) {
            setState("down");
            Metrics.get().setAiActivity(null);
            main.post(() -> cb.onError("AI 异常: " + e.getMessage()));
        }
    }

    /** at most two spoken fillers per turn (one per tool round) - more than that is noise */
    private volatile int fillersThisTurn;

    private void finishRound(String base, ConfigStore cfg, List<Msg> msgs, List<McpClient.Tool> tools,
                             StringBuilder full, boolean[] firstToken, long t0, int depth,
                             boolean remember, Accum acc, Callback cb) {
        int maxCalls = ConfigStore.get(ctx).mcpMaxCalls() - countToolMsgs(msgs);
        Log.i("AiClient", "round depth=" + depth + " finish=" + acc.finish
                + " text=" + acc.full.length() + " reasoning=" + acc.reasoning
                + " tools=" + (tools == null ? 0 : tools.size())
                + " calls=" + acc.toolCalls.size() + " hidden=" + acc.raw.length()
                + " effort=" + cfg.aiReasoning()
                + " round_ms=" + (System.currentTimeMillis() - t0));
        // Hybrid-thinking endpoints sometimes leave the tool call in the TEXT channel
        // ("<tool_call><parameter name=..>..</parameter>") and never report a
        // structured delta: without this the model just talks itself into believing it
        // has no tools, which is exactly how "MCP 不生效" looks from the outside.
        // one round deeper than the structured window: a fake call in the text is worth one
        // extra hop, because that is exactly what this model does when it runs out of budget
        if (acc.toolCalls.isEmpty() && depth <= MAX_TOOL_ROUNDS && maxCalls > 0) {
            List<ToolCall> recovered = recoverTextCalls(acc, tools);
            if (!recovered.isEmpty()) {
                acc.toolCalls.addAll(recovered);
                Log.i("AiClient", "recovered " + recovered.size() + " text tool call(s): "
                        + namesOf(recovered));
            }
        }
        if (acc.toolCalls.isEmpty() && acc.raw.length() > 0) {
            Log.i("AiClient", "no tool to run, giving back " + acc.raw.length() + " hidden chars");
            acc.unhide();
        }
        if (!acc.toolCalls.isEmpty() && depth <= MAX_TOOL_ROUNDS && maxCalls > 0) {
            List<Msg> next = new ArrayList<>(msgs);
            List<String> callNames = new ArrayList<>();
            Msg as = new Msg("assistant", full.toString());
            as.toolCalls = new JSONArray();
            next.add(as);
            for (ToolCall tc : acc.toolCalls) {
                if (tc.id == null || tc.id.isEmpty())
                    tc.id = "call_" + Integer.toHexString(Math.abs((tc.name + "#" + depth).hashCode()));
                if (tc.name != null) callNames.add(tc.name);
                if (filler != null && cfg.aiFillers() && fillersThisTurn < 2) {
                    fillersThisTurn++;
                    try { filler.onToolRound(callNames, depth); }
                    catch (Exception ignored) {}
                }
                McpClient.Tool tool = find(tools, tc.name);
                String result;
                if (tool == null) {
                    result = "unknown tool " + tc.name;
                } else {
                    String cached = MemoryPrefetch.cachedFor(tool.name, tc.arguments);
                    if (cached != null) {
                        // exactly what the prompt already carries: answer it locally, no round-trip
                        Log.i("AiClient", "tool " + tc.name
                                + " served from the prefetched memory (no network)");
                        Msg hit = new Msg("tool", capResult(cached));
                        hit.toolCallId = tc.id; hit.callId = tc.id; hit.toolName = tc.name;
                        as.toolCalls.put(toolCallJson(tc));
                        next.add(hit);
                        if (--maxCalls <= 0) break;
                        continue;
                    }
                    Metrics.get().setAiActivity("MCP: " + tc.name);
                    UiHub.fireAiStatus("调用工具 " + tc.name + "…");
                    Log.i("AiClient", "tool " + tc.name + " args=" + abbrev(tc.arguments));
                    try {
                        JSONObject args = tc.arguments == null || tc.arguments.trim().isEmpty()
                                ? new JSONObject() : new JSONObject(tc.arguments);
                        result = mcp.call(tool.url, tool.headers, tool.token, tool.name, args);
                    } catch (Exception e) {
                        result = "tool error: " + e.getMessage();
                    }
                    Log.i("AiClient", "tool " + tc.name + " -> " + abbrev(result));
                    if (result != null && result.length() > MAX_TOOL_RESULT)
                        Log.i("AiClient", "tool " + tc.name + " result cut from " + result.length()
                                + " to " + MAX_TOOL_RESULT + " chars");
                }
                Metrics.get().setAiActivity(null);
                Msg tm = new Msg("tool", capResult(result));
                tm.toolCallId = tc.id;
                tm.callId = tc.id;
                tm.toolName = tc.name;
                as.toolCalls.put(toolCallJson(tc));
                next.add(tm);
                if (--maxCalls <= 0) break;
            }
            lastCalls = callNames;
            UiHub.fireAiStatus("工具查完，继续生成…");
            runRound(base, cfg, next, tools, full, firstToken, t0, depth + 1, remember, cb);
            return;
        }

        // never read an inline call out loud (that markup is what the model wrote, not an answer)
        if (full.length() > 0 && looksLikeCallText(full.toString())) {
            Log.w("AiClient", "answer was only an inline tool call: " + abbrev(full.toString()));
            full.setLength(0);
            full.append("工具查完了，但模型这轮只输出了调用格式、没给结论：再说一次试试，或把思考强度调高一档。");
        }
        boolean ok = full.length() > 0;   // StringBuilder.isEmpty() is API 29+
        if (ok && remember) {
            synchronized (LOCK) {
                HISTORY.add(new String[]{"assistant", full.toString()});
                while (HISTORY.size() > MAX_ROUNDS * 2) HISTORY.remove(0);
            }
            saveHistory();
            noteLog("assistant", full.toString(), turnTag);
        }
        setState(ok ? "up" : "down");
        Metrics.get().setAiActivity(null);
        UiHub.fireAiStatus(null);
        if (ok) {
            main.post(() -> cb.onDone(full.toString()));
        } else {
            final String why = acc.stalled
                    ? "AI 端点 " + (STALL_MS / 1000) + " 秒没有输出任何内容：检查 ai_base / 网络，或把思考强度调低"
                    : acc.reasoning > 0
                    ? "AI 只输出了思考内容、没有正文（finish=" + acc.finish
                            + "）：把 Web 页的“思考强度”调低或选“无思考”再试"
                    : "AI 返回为空";
            main.post(() -> cb.onError(why));
        }
    }

    private static JSONObject toolCallJson(ToolCall tc) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", tc.id == null ? ("call_" + Math.abs(tc.name.hashCode())) : tc.id);
            o.put("type", "function");
            o.put("function", new JSONObject().put("name", tc.name)
                    .put("arguments", tc.arguments == null ? "{}" : tc.arguments));
        } catch (Exception ignored) {}
        return o;
    }

    /**
     * One MCP result, as it goes back into the conversation. Uncapped, a memory/aggregator
     * reply of a few thousand characters is re-prefilled by *every* later round of the turn,
     * so a three round turn pays for it three times.
     */
    private static final int MAX_TOOL_RESULT = 1500;

    private static String capResult(String s) {
        if (s == null) return "";
        if (s.length() <= MAX_TOOL_RESULT) return s;
        return s.substring(0, MAX_TOOL_RESULT) + " …[工具返回已截断，原长 " + s.length() + " 字]";
    }

    // ---------- intent routing ----------

    /** Groups offered whatever was asked. Empty on purpose: measured 2026-12-16, offering
     *  the 7 memory tools on every turn made the model read memory for "1+1" and "讲个冷笑话"
     *  anyway (1 round ≈ +5 s each, 5.6 s -> 10.3 s). Instead the router's memory words cover
     *  the questions that really are about the past, and the system prompt forbids the model
     *  from narrating which tools it was given - that is what made "你还在吗" answer
     *  "这一轮没有记忆 MCP" out loud. */
    private static final String[] ROUTE_ALWAYS = { };
    /** tool-name group -> words in the question that make that group relevant.
     *  The group is the part before the first '-', e.g. "hefeng-get_weather_now" -> "hefeng".
     *  Feeding 119 tools costs 13.7k prompt tokens per round; the pen only ever needs a
     *  handful of groups per question (measured 2026-12-16: 30 tools = 6.8k). */
    private static final String[][] ROUTE_WORDS = {
        { "memory",     "记忆,记得,记住,还记得,上次,之前,刚才,我叫,名字,喜欢,习惯,提醒,历史,聊过,说过,收藏,你是谁,我是谁,认识,还在吗,你在吗,在不在,聊到哪,介绍,自己,身份" },
        { "hefeng",     "天气,气象,气温,温度,湿度,下雨,下雪,预报,穿衣,穿什么,好冷,太冷,冷不冷,好热,太热,热不热,风力,空气质量,污染,pm2.5,uv,防晒,weather" },
        { "amap",       "天气,气象,温度,附近,周边,地址,在哪,位置,地图,导航,怎么走,路线,公交,地铁,开车,骑行,距离,多远,geo,amap" },
        { "tavily",     "搜索,搜一下,查,找一下,新闻,最新,是什么,为什么,谁,意思,资料,价格,排行,推荐,了解,what,who,how" },
        { "miot",       "灯,空调,插座,开关,窗帘,扫地机,净化器,加湿器,电视,热水器,米家,设备,家里,冰箱,风扇,水温" },
        { "onessh",     "服务器,ssh,远程,主机,进程,端口,磁盘,内存,日志,部署,重启,服务,systemd,容器,docker" },
        { "mac",        "电脑,mac,笔记本,下载,截屏,屏幕,游戏,少年三国志,怪物,关卡,阵容,战力,体力" },
        { "solidcraft", "建模,零件,工程图,stl,三维,实体,尺寸,导出,装配" },
        { "playwright", "网页,浏览器,网站,表单,登录,填表,打开页面,抓取" },
    };

    private static String toolGroup(String name) {
        if (name == null) return "";
        int i = name.indexOf('-');
        return i > 0 ? name.substring(0, i) : name;
    }

    /** the tools this question could plausibly need; the full catalog when nothing matches */
    static List<McpClient.Tool> routeTools(List<McpClient.Tool> all, String q) {
        if (all == null || all.isEmpty()) return all;
        String s = (q == null ? "" : q).toLowerCase();
        java.util.Set<String> want = new java.util.LinkedHashSet<>();
        for (String g : ROUTE_ALWAYS) want.add(g);
        for (String[] rw : ROUTE_WORDS) {
            for (String w : rw[1].split(",")) {
                if (!w.isEmpty() && s.contains(w)) { want.add(rw[0]); break; }
            }
        }
        // nothing but the always-on groups matched: a plain question can still need a
        // search, so add the search group (measured: 13 tools, not the whole catalog)
        if (want.equals(new java.util.LinkedHashSet<>(java.util.Arrays.asList(ROUTE_ALWAYS))))
            for (String[] rw : ROUTE_WORDS) if ("tavily".equals(rw[0])) want.add(rw[0]);
        List<McpClient.Tool> out = new ArrayList<>();
        for (McpClient.Tool t : all)
            if (want.contains(toolGroup(t.name))) out.add(t);
        return out.isEmpty() ? all : out;
    }

    private static String cap(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int cut = max;
        // do not end mid-emoji / mid-surrogate-pair
        if (Character.isHighSurrogate(s.charAt(cut))) cut--;
        return s.substring(0, cut) + "…";
    }

    private static McpClient.Tool find(List<McpClient.Tool> tools, String name) {
        if (name == null) return null;
        for (McpClient.Tool t : tools) if (name.equals(t.callName) || name.equals(t.name)) return t;
        return null;
    }

    // ---------- request bodies ----------

    private JSONObject chatBody(ConfigStore cfg, List<Msg> msgs, List<McpClient.Tool> tools) throws Exception {
        JSONObject body = new JSONObject();
        String m = cfg.aiModel();
        body.put("model", m.isEmpty() ? "default" : m);
        body.put("stream", cfg.aiStream());
        applyReasoning(body, cfg, reasoningBroken);
        JSONArray arr = new JSONArray();
        String sys = systemPrompt(cfg, tools != null && !tools.isEmpty());
        if (!sys.isEmpty()) arr.put(new JSONObject().put("role", "system").put("content", sys));
        for (Msg msg : msgs) {
            if ("system".equals(msg.role)) continue;
            JSONObject o = new JSONObject();
            o.put("role", msg.role);
            if (msg.content != null) o.put("content", msg.content);
            if (msg.toolCalls != null) o.put("tool_calls", msg.toolCalls);
            if (msg.toolCallId != null) o.put("tool_call_id", msg.toolCallId);
            arr.put(o);
        }
        body.put("messages", arr);
        JSONArray t = toolsJson(tools);
        if (t != null) body.put("tools", t);
        return body;
    }

    private JSONObject responsesBody(ConfigStore cfg, List<Msg> msgs, List<McpClient.Tool> tools) throws Exception {
        JSONObject body = new JSONObject();
        String m = cfg.aiModel();
        body.put("model", m.isEmpty() ? "default" : m);
        body.put("stream", cfg.aiStream());
        applyReasoningResponses(body, cfg, reasoningBroken);
        JSONArray input = new JSONArray();
        String sys = systemPrompt(cfg, tools != null && !tools.isEmpty());
        if (!sys.isEmpty()) input.put(new JSONObject().put("type", "message").put("role", "system")
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "input_text").put("text", sys))));
        for (Msg msg : msgs) {
            if ("system".equals(msg.role)) continue;
            if (msg.toolName != null) {
                if ("tool".equals(msg.role)) {
                    input.put(new JSONObject().put("type", "function_call_output")
                            .put("call_id", msg.callId).put("output", msg.content));
                } else {
                    input.put(new JSONObject().put("type", "function_call")
                            .put("call_id", msg.callId).put("name", msg.toolName)
                            .put("arguments", msg.content == null ? "{}" : msg.content));
                }
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("type", "message");
            item.put("role", msg.role);
            item.put("content", new JSONArray().put(new JSONObject()
                    .put("type", "user".equals(msg.role) ? "input_text" : "output_text")
                    .put("text", msg.content == null ? "" : msg.content)));
            input.put(item);
        }
        body.put("input", input);
        JSONArray t = toolsJson(tools);
        if (t != null) body.put("tools", t);
        return body;
    }

    private JSONArray toolsJson(List<McpClient.Tool> tools) {
        if (tools == null || tools.isEmpty()) return null;
        JSONArray t = new JSONArray();
        for (McpClient.Tool x : tools) {
            try {
                JSONObject fn = new JSONObject();
                fn.put("name", x.callName);
                // aggregator descriptions are essay-length (mcphub: 35 KB of 77 KB), and
                // every byte of them is prefilled before the model writes a single token
                String d = cap(x.description == null ? x.server : x.description, 300);
                // the note goes after the cap so it always survives: a line next to the
                // function moves this model far more than another paragraph in the prompt
                if (x.name != null && x.name.endsWith("read_memory")
                        && !MemoryPrefetch.text().isEmpty())
                    d += " 〔已预读：system://boot 与 core://my_user 的内容就在系统提示里，"
                       + "不用再调本工具读它们；写记忆或读别的 uri 才用〕";
                fn.put("description", d);
                fn.put("parameters", x.schema != null ? x.schema
                        : new JSONObject().put("type", "object").put("properties", new JSONObject()));
                t.put(new JSONObject().put("type", "function").put("function", fn));
            } catch (Exception ignored) {}
        }
        return t.length() == 0 ? null : t;
    }

    // ---------- thinking intensity ----------

    /**
     * Thinking intensity. OpenAI-compatible gateways take reasoning_effort on
     * chat/completions (verified against api.example.com: none/minimal cut a 9 s reply to
     * under 1 s and stop the model from only emitting reasoning); "default" sends nothing
     * so endpoints that do not know the field keep working.
     */
    private static void applyReasoning(JSONObject body, ConfigStore cfg, boolean skip) {
        String v = ConfigStore.normReasoning(cfg.aiReasoning());
        if (v.equals("default") || skip) return;
        try { body.put("reasoning_effort", v); } catch (Exception ignored) {}
    }

    private static void applyReasoningResponses(JSONObject body, ConfigStore cfg, boolean skip) {
        String v = ConfigStore.normReasoning(cfg.aiReasoning());
        if (v.equals("default") || skip) return;
        if (v.equals("xhigh")) v = "high";
        try { body.put("reasoning", new JSONObject().put("effort", v)); } catch (Exception ignored) {}
    }

    /** HTTP status/wording that means "this endpoint does not accept the thinking field". */
    static boolean rejectsReasoning(int code, String err) {
        if (code != 400 && code != 422) return false;
        String e = err == null ? "" : err.toLowerCase();
        return e.contains("reasoning_effort") || e.contains("reasoning")
                || e.contains("unknown field") || e.contains("unknown parameter")
                || e.contains("unexpected key") || e.contains("unsupported parameter")
                || e.contains("additional properties");
    }

    /**
     * Instruction prefix for every round. Without it a hybrid-thinking model happily
     * answers "我没有 MCP 工具": the tools are in the request, but nothing tells the model
     * to use them or to stop faking calls as prose.
     */
    /** long-term memory already read for us (MemoryPrefetch) - the reason a "你是谁" turn
     *  no longer spends two MCP rounds before it can start answering */
    static String memoryBlock(ConfigStore cfg) {
        if (!cfg.memPrefetch()) return "";
        String m = MemoryPrefetch.text();
        if (m.isEmpty()) return "";
        return "【已预读的长期记忆（Nocturne）】\n" + m
                + "\n【硬性要求】上面就是 system://boot 和 core://my_user 的当前内容，再调用 "
                + "read_memory 读这两个 uri 只会拿回一模一样的文本，纯属浪费时间。"
                + "回答「你是谁 / 我之前说过什么 / 我的偏好 / 我在做什么项目」直接用上面的内容，"
                + "这一轮不要调用 read_memory；只有要写入记忆、或要找上面没有的其它 uri 时才用记忆工具。";
    }

    static String systemPrompt(ConfigStore cfg, boolean hasTools) {
        StringBuilder sb = new StringBuilder();
        String custom = cfg.aiSystem();
        if (custom != null && !custom.trim().isEmpty()) sb.append(custom.trim());
        if (ConfigStore.normReasoning(cfg.aiReasoning()).equals("none")) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("本轮不开启思考：不要输出推理过程，直接给答案。");
        }
        if (hasTools) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("你有一批可调用的工具（function calling）。需要实时信息（天气、空气、地图、路线、设备、"
                    + "服务器、网页、过往记忆等）时必须通过 function calling 真正调用工具，参数按 schema 用 JSON；"
                    + "禁止把调用写成正文文本（如 <tool_call>、<parameter …>、{\"tool\":…}），"
                    + "也禁止声称自己没有工具。工具报错时如实说明，不要编造数据。"
                    + "**不需要外部信息时就不要调用工具**：闲聊、算术、常识、翻译直接回答，"
                    + "也不要为了「先看看记忆」而调用工具——每次调用都会多花一整轮。回答简短、口语化。"
                    + "**不要谈论你这一轮有哪些工具**（不要说「没有记忆工具 / 只有搜索工具」这类话），"
                    + "需要外部信息就直接调用，不需要就当工具不存在；"
                    + "也不要在回答里复盘自己上一轮的判断或对助手自己的表现做旁白。"
                    + "记忆工具只有在问题真的指向过去时才用（我之前说过 / 记得吗 / 我的习惯偏好 / 我们聊到哪）；"
                    + "算术、常识、闲聊、天气、查询都算不得『指向过去』，那种情况直接回答。");
        }
        String mem = memoryBlock(cfg);
        if (!mem.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(mem);
        }
        return sb.toString();
    }

    // ---------- text-channel ("fake") tool calls ----------

    private static final String[] CALL_MARKERS = {
            "<tool_call>", "<tool_call", "<function=", "<function name=",
            "<parameter", "</function>", "</tool_call", "<|tool", "</tool>",
    };

    /**
     * Where an inline tool call starts inside a streamed answer, or -1. The stream bridge
     * cuts the answer there: everything from the marker on is markup the model wrote for a
     * parser, not something the speaker should read (2026-12-16: it read out "<parameter"
     * and "=uri>core://tools/weather" because the sentence splitter cut the tag in half).
     */
    static int callMarkupIndex(String t) {
        if (t == null || t.isEmpty()) return -1;
        int best = -1;
        for (String m : CALL_MARKERS) {
            int i = t.indexOf(m);
            if (i >= 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    /** true when the text is (essentially) an inline tool call rather than an answer */
    static boolean looksLikeCallText(String t) {
        String s = t == null ? "" : t.trim();
        if (s.isEmpty()) return false;
        if (s.startsWith("<")) {
            for (String m : CALL_MARKERS) if (s.contains(m)) return true;
            return false;
        }
        return s.startsWith("{") && s.endsWith("}") && pseudoJson(s) != null;
    }

    /** pull a text-channel tool call out of the round so it can still be executed */
    private static List<ToolCall> recoverTextCalls(Accum acc, List<McpClient.Tool> tools) {
        String txt = acc.raw.toString();
        boolean fromAnswer = false;
        if (txt.trim().isEmpty()) {
            txt = acc.full.toString();
            fromAnswer = true;
        }
        if (!looksLikeCallText(txt)) return java.util.Collections.emptyList();
        List<ToolCall> out = parseCallText(txt, tools);
        if (out.isEmpty()) return out;
        if (fromAnswer) acc.full.setLength(0);     // the "answer" was only the fake call
        acc.raw.setLength(0);
        return out;
    }

    /**
     * Qwen-style inline calls, in the two shapes seen in the wild:
     *   &lt;function=NAME&gt;&lt;parameter name="k"&gt;v&lt;/parameter&gt;&lt;/function&gt;
     *   NAME&gt;&lt;parameter name="k"&gt;v&lt;/parameter&gt;&lt;/function&gt;  (opening tags stripped upstream)
     * plus a bare {"tool":NAME,"arguments":{...}} object.
     * Only names that resolve to a real tool survive, so prose never turns into a call.
     */
    static List<ToolCall> parseCallText(String text, List<McpClient.Tool> tools) {
        List<ToolCall> out = new ArrayList<>();
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return out;
        if (t.startsWith("{")) {
            ToolCall one = pseudoJson(t);
            if (one != null) out.add(one);
        } else {
            java.util.List<int[]> spans = new ArrayList<>();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<(?:function[ =]\"?|)([A-Za-z0-9_\\-.:]{2,90})\"?>").matcher(t);
            java.util.List<String> names = new ArrayList<>();
            while (m.find()) {
                names.add(m.group(1));
                spans.add(new int[]{m.end(), t.length()});
                if (spans.size() > 1) spans.get(spans.size() - 2)[1] = m.start();
            }
            for (int i = 0; i < names.size(); i++) {
                String body = t.substring(spans.get(i)[0], spans.get(i)[1]);
                ToolCall tc = new ToolCall();
                tc.name = names.get(i);
                tc.arguments = paramsJson(body).toString();
                out.add(tc);
            }
        }
        List<ToolCall> kept = new ArrayList<>();
        for (ToolCall tc : out) {
            if (tc.name == null || isTagName(tc.name)) continue;
            if (find(tools, tc.name) != null) { kept.add(tc); continue; }
            McpClient.Tool t2 = fuzzyTool(tools, tc.name);
            if (t2 != null) {
                Log.i("AiClient", "tool name drift: " + tc.name + " -> " + t2.callName);
                tc.name = t2.callName;
                kept.add(tc);
            } else {
                Log.w("AiClient", "ignored text call, no such tool: " + tc.name);
            }
        }
        return kept;
    }

    /** <parameter name="k">v</parameter> (also <parameter=k>v</parameter>) -> JSON object */
    private static JSONObject paramsJson(String body) {
        JSONObject args = new JSONObject();
        java.util.regex.Matcher pm = java.util.regex.Pattern.compile(
                "<parameter[^>]*?(?:name=\"([^\"]+)\"|=([A-Za-z0-9_\\-.]+))[^>]*>(.*?)</parameter>",
                java.util.regex.Pattern.DOTALL).matcher(body == null ? "" : body);
        while (pm.find()) {
            String key = pm.group(1) != null ? pm.group(1) : pm.group(2);
            putArg(args, key, pm.group(3));
        }
        return args;
    }

    private static void putArg(JSONObject args, String key, String val) {
        if (key == null || key.trim().isEmpty()) return;
        String v = val == null ? "" : val.trim();
        Object parsed = v;
        try {
            if (v.matches("-?\\d+")) parsed = Long.valueOf(v);
            else if (v.matches("-?\\d+\\.\\d+")) parsed = Double.valueOf(v);
            else if ("true".equals(v) || "false".equals(v)) parsed = Boolean.valueOf(v);
            else if (v.startsWith("{")) parsed = new JSONObject(v);
            else if (v.startsWith("[")) parsed = new JSONArray(v);
        } catch (Exception ignored) {
            parsed = v;
        }
        try { args.put(key.trim(), parsed); } catch (Exception ignored) {}
    }

    /** {"tool":NAME,"arguments":{...}} / {"function":{"name":..,"arguments":..}} */
    static ToolCall pseudoJson(String s) {
        try {
            JSONObject o = new JSONObject(s.trim());
            JSONObject fn = o.optJSONObject("function");
            JSONObject src = fn != null ? fn : o;
            String name = src.optString("name", src.optString("tool",
                    src.optString("tool_name", o.optString("tool_name"))));
            if (name == null || name.trim().isEmpty()) return null;
            Object a = src.opt("arguments");
            if (a == null) a = src.opt("parameters");
            if (a == null) a = src.opt("args");
            if (a == null) a = src.opt("input");
            String args = a == null ? "{}" : (a instanceof JSONObject ? a.toString() : String.valueOf(a));
            new JSONObject(args);                       // must be an object, not prose
            ToolCall tc = new ToolCall();
            tc.name = name.trim();
            tc.arguments = args;
            return tc;
        } catch (Exception e) {
            return null;
        }
    }

    /** the wrapper tags themselves match the name pattern; they are never tools */
    static boolean isTagName(String n) {
        String t = n.toLowerCase().replace(":", "");
        return t.equals("tool_call") || t.equals("tool_calls") || t.equals("function")
                || t.equals("parameters") || t.equals("parameter") || t.equals("antmlfunction")
                || t.equals("antmlparameter") || t.equals("antmltool_call");
    }

    /** tolerate name drift: "hefeng.get.weather.now" vs "hefeng-get_weather_now" */
    private static McpClient.Tool fuzzyTool(List<McpClient.Tool> tools, String raw) {
        if (tools == null || raw == null) return null;
        String a = bare(raw);
        if (a.length() < 4) return null;
        McpClient.Tool hit = null;
        for (McpClient.Tool t : tools) {
            String b = bare(t.callName), c = bare(t.name);
            if (a.equals(b) || a.equals(c) || b.endsWith(a) || c.endsWith(a)
                    || a.endsWith(b) || a.endsWith(c)) {
                if (hit != null) return null;           // ambiguous: refuse to guess
                hit = t;
            }
        }
        return hit;
    }

    private static String bare(String s) {
        StringBuilder sb = new StringBuilder();
        for (String part : (s == null ? "" : s).split("[^A-Za-z0-9]+")) {
            if (part.isEmpty() || "mcp".equals(part) || "function".equals(part)) continue;
            sb.append(part.toLowerCase());
        }
        return sb.toString();
    }

    /** how many tool results are already in this request (= calls spent this ask) */
    private static int countToolMsgs(List<Msg> msgs) {
        int n = 0;
        if (msgs != null) for (Msg m : msgs) if ("tool".equals(m.role)) n++;
        return n;
    }

    private static String namesOf(List<ToolCall> calls) {
        StringBuilder sb = new StringBuilder();
        for (ToolCall tc : calls) sb.append(sb.length() > 0 ? "," : "").append(tc.name);
        return sb.toString();
    }

    /** org markers etc. -> earliest marker position in the text tail, -1 when clean */
    private static int markerStart(CharSequence sb) {
        int best = -1;
        for (String m : CALL_MARKERS) {
            int i = indexOf(sb, m);
            if (i >= 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    private static int indexOf(CharSequence s, String sub) {
        int n = s.length(), m = sub.length();
        outer:
        for (int i = 0; i + m <= n; i++) {
            for (int j = 0; j < m; j++) if (s.charAt(i + j) != sub.charAt(j)) continue outer;
            return i;
        }
        return -1;
    }

    /**
     * Length of a trailing fragment that may still grow into a call marker ("<mcphub__hefeng"
     * — some gateways strip the opening tag and leave only the tool-name tag), so it is held
     * back for a moment instead of being spoken.
     */
    private static int openTagLen(CharSequence sb) {
        int n = sb.length();
        for (int i = n - 1; i >= 0; i--) {
            if (sb.charAt(i) != '<') continue;
            if (i == n - 1) return 1;
            for (int j = i + 1; j < n; j++) {
                char d = sb.charAt(j);
                boolean nameChar = (d >= 'a' && d <= 'z') || (d >= 'A' && d <= 'Z')
                        || (d >= '0' && d <= '9') || d == '_' || d == '-' || d == '.'
                        || d == ':' || d == '/' || d == '=';
                if (!nameChar) return 0;
            }
            return Math.min(n - i, 96);
        }
        return 0;
    }

    /** Android org.json turns a JSON null into the string "null" through optString. */
    private static String text(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return null;
        Object v = o.opt(key);
        return v == null ? null : String.valueOf(v);
    }

    // ---------- SSE parsing (both formats) ----------

    private static final class Accum {
        final StringBuilder full;
        final boolean[] first;
        final long t0;
        final Callback cb;
        final List<ToolCall> toolCalls = new ArrayList<>();
        final java.util.Map<Integer, ToolCall> byIndex = new java.util.HashMap<>();
        /** text pulled out of the answer because it is an inline tool call */
        final StringBuilder raw = new StringBuilder();
        /** stream tail not classified yet (a marker may be split across deltas) */
        final StringBuilder tail = new StringBuilder();
        boolean hidden;
        int reasoning;
        String finish = "-";
        /** set by a delta that carries usable content; keeps the stall watchdog honest */
        boolean live;
        /** the stream went quiet without ever producing anything usable */
        boolean stalled;
        private boolean reasoningNoted;

        final boolean hide;   // only withhold text we can still act on

        Accum(StringBuilder full, boolean[] first, long t0, Callback cb, boolean hide) {
            this.full = full; this.first = first; this.t0 = t0; this.cb = cb; this.hide = hide;
        }

        /**
         * Text delta. Everything from an inline-call marker on is kept out of the answer
         * (it would otherwise be TTS-read aloud and poison the history) and is parsed as a
         * tool call when the round ends.
         */
        void token(String delta) {
            if (delta == null || delta.isEmpty()) return;
            live = true;
            if (hidden) { raw.append(delta); return; }
            if (!hide) { emit(delta); return; }
            tail.append(delta);
            int at = markerStart(tail);
            if (at >= 0) {
                emit(tail.substring(0, at));
                raw.append(tail.substring(at));
                tail.setLength(0);
                hidden = true;
                return;
            }
            int cut = tail.length() - openTagLen(tail);
            if (cut > 0) {
                emit(tail.substring(0, cut));
                tail.delete(0, cut);
            }
        }

        private void emit(String s) {
            if (s == null || s.isEmpty()) return;
            if (!first[0]) {
                first[0] = true;
                Metrics.get().setAiLatency(System.currentTimeMillis() - t0);
                Metrics.get().setAiActivity("输出中");
                UiHub.fireAiStatus(null);      // the answer is on screen now
            }
            full.append(s);
            // single reader thread -> posting in order keeps the UI stream ordered
            MAIN.post(() -> cb.onToken(s));
        }

        /** reasoning deltas are invisible to the user: say so instead of looking stuck */
        void noteReasoning() {
            live = true;
            if (reasoningNoted) return;
            reasoningNoted = true;
            Metrics.get().setAiActivity("推理中");
            UiHub.fireAiStatus("模型在推理（思考强度没生效）…");
        }

        /** hand back withheld text: better an odd sentence than a silent answer */
        void unhide() {
            if (raw.length() == 0) return;
            emit(raw.toString());
            raw.setLength(0);
        }

        void finish() {
            if (tail.length() > 0) {
                emit(tail.toString());
                tail.setLength(0);
            }
            for (ToolCall call : toolCalls) {
                if (call.arguments == null && call.args.length() > 0) call.arguments = call.args.toString();
                if (call.name != null) call.name = call.name.trim();
            }
        }
    }

    /**
     * Feed the answer to acc while it is still arriving. The old code did
     * body().string() first, i.e. it waited for the whole generation: the pen stayed on
     * "正在思考…" for every second the model typed, TTS only started once the answer was
     * already finished, and a stalled endpoint was indistinguishable from a slow one.
     * Returns the raw body when the endpoint answered with plain JSON (null once the SSE
     * path was used), so the non-stream fallback still works.
     */
    private String readBody(Response r, String ct, boolean responses, Accum acc) throws Exception {
        if (r.body() == null) return "";
        okio.BufferedSource src = r.body().source();
        boolean sse = ct != null && ct.contains("event-stream");
        StringBuilder plain = sse ? null : new StringBuilder();
        long lastLive = System.currentTimeMillis();
        String line;
        while ((line = src.readUtf8Line()) != null) {
            if (!sse) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                // some gateways stream SSE while still labelling it application/json
                if (t.startsWith("data:")) sse = true;
                else { plain.append(line).append('\n'); continue; }
            }
            if (!feedLine(line, responses, acc)) break;
            if (acc.live) { acc.live = false; lastLive = System.currentTimeMillis(); }
            else if (acc.full.length() == 0 && acc.toolCalls.isEmpty()
                    && System.currentTimeMillis() - lastLive > STALL_MS) {
                Log.w("AiClient", "stream produced nothing usable for " + (STALL_MS / 1000) + "s");
                acc.stalled = true;
                break;
            }
        }
        if (!sse) return plain.toString();
        acc.finish();
        return null;
    }

    /** one SSE line; false once the stream reports [DONE] */
    private boolean feedLine(String line, boolean responses, Accum acc) throws Exception {
        if (!line.startsWith("data:")) return true;
        String payload = line.substring(5).trim();
        if (payload.equals("[DONE]")) return false;
        if (payload.isEmpty()) return true;
        if (responses) parseResponsesEvent(payload, acc);
        else parseChatEvent(payload, acc);
        return true;
    }

    /** chat/completions: choices[0].delta.{content,tool_calls} */
    private void parseChatEvent(String payload, Accum acc) throws Exception {
        JSONObject o = new JSONObject(payload);
        JSONArray ch = o.optJSONArray("choices");
        if (ch == null || ch.length() == 0) return;
        JSONObject c = ch.getJSONObject(0);
        String fr = text(c, "finish_reason");
        if (fr != null && !fr.isEmpty()) acc.finish = fr;
        JSONObject d = c.optJSONObject("delta");
        if (d != null) {
            String piece = text(d, "content");
            if (piece != null) acc.token(piece);
            String rs = text(d, "reasoning_content");
            if (rs != null) { acc.reasoning += rs.length(); acc.noteReasoning(); }
        }
        if (d != null) {
            JSONArray tcs = d.optJSONArray("tool_calls");
            if (tcs != null) {
                for (int i = 0; i < tcs.length(); i++) {
                    JSONObject tc = tcs.getJSONObject(i);
                    int idx = tc.optInt("index", acc.byIndex.size());
                    ToolCall call = acc.byIndex.get(idx);
                    if (call == null) {
                        call = new ToolCall();
                        acc.byIndex.put(idx, call);
                        acc.toolCalls.add(call);
                    }
                    if (!tc.isNull("id")) call.id = tc.optString("id");
                    JSONObject fn = tc.optJSONObject("function");
                    if (fn != null) {
                        if (fn.has("name")) call.name = (call.name == null ? "" : call.name) + fn.optString("name");
                        String a = text(fn, "arguments");
                        if (a != null) { acc.live = true; call.args.append(a); }
                    }
                }
            }
        }
    }

    /** responses: output_text.delta / function_call items + argument deltas */
    private void parseResponsesEvent(String payload, Accum acc) throws Exception {
        JSONObject o = new JSONObject(payload);
        String type = o.optString("type");
        switch (type) {
            case "response.output_text.delta":
                acc.token(o.optString("delta"));
                break;
            case "response.output_item.added": {
                JSONObject item = o.optJSONObject("item");
                if (item != null && "function_call".equals(item.optString("type"))) {
                    ToolCall call = new ToolCall();
                    call.id = item.optString("call_id", item.optString("id"));
                    call.name = item.optString("name");
                    acc.byIndex.put(acc.byIndex.size(), call);
                    acc.toolCalls.add(call);
                }
                break;
            }
            case "response.function_call_arguments.delta": {
                String id = o.optString("item_id");
                acc.live = true;
                for (ToolCall call : acc.toolCalls) {
                    if (id.equals(call.id)) {
                        call.args.append(o.optString("delta"));
                        break;
                    }
                }
                break;
            }
            case "response.output_item.done": {
                JSONObject item = o.optJSONObject("item");
                if (item != null && "function_call".equals(item.optString("type"))) {
                    String id = item.optString("call_id", item.optString("id"));
                    for (ToolCall call : acc.toolCalls) {
                        if (id != null && id.equals(call.id)) {
                            call.arguments = item.optString("arguments", call.arguments);
                        }
                    }
                }
                break;
            }
            case "response.reasoning_summary_text.delta":
            case "response.reasoning_text.delta":
                acc.noteReasoning();
                break;
            case "response.error":
            case "response.failed":
                Log.w("AiClient", "responses error: " + payload);
                break;
            default:
                break;
        }
    }

    /** tool calls from a non-streaming body, either format */
    private List<ToolCall> collectToolCalls(String json, boolean responses) {
        List<ToolCall> out = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(json);
            if (!responses) {
                JSONArray ch = o.optJSONArray("choices");
                if (ch != null && ch.length() > 0) {
                    JSONObject m = ch.getJSONObject(0).optJSONObject("message");
                    JSONArray tcs = m == null ? null : m.optJSONArray("tool_calls");
                    if (tcs != null) {
                        for (int i = 0; i < tcs.length(); i++) {
                            JSONObject tc = tcs.getJSONObject(i);
                            ToolCall call = new ToolCall();
                            call.id = tc.optString("id");
                            JSONObject fn = tc.optJSONObject("function");
                            call.name = fn == null ? null : fn.optString("name");
                            call.arguments = fn == null ? null : fn.optString("arguments");
                            out.add(call);
                        }
                    }
                }
            } else {
                JSONArray items = o.optJSONArray("output");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.getJSONObject(i);
                        if (!"function_call".equals(item.optString("type"))) continue;
                        ToolCall call = new ToolCall();
                        call.id = item.optString("call_id", item.optString("id"));
                        call.name = item.optString("name");
                        call.arguments = item.optString("arguments");
                        out.add(call);
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** .output_text or concatenated output[].content[].text from a responses body */
    static String responsesText(String json) {
        try {
            JSONObject o = new JSONObject(json);
            StringBuilder sb = new StringBuilder();
            JSONArray items = o.optJSONArray("output");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    JSONArray content = item.optJSONArray("content");
                    if (content == null) continue;
                    for (int j = 0; j < content.length(); j++) {
                        JSONObject c = content.getJSONObject(j);
                        if (c.has("text")) sb.append(c.optString("text"));
                    }
                }
            }
            if (sb.length() == 0 && o.has("output_text")) sb.append(o.optString("output_text"));
            return sb.length() == 0 ? null : sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Why the endpoint answered with something that is not a completion.
     * Returns null when the body looks like a normal (non-streaming) completion.
     */
    static String nonStreamProblem(String body, String contentType) {
        String t = body == null ? "" : body.trim();
        if (t.isEmpty()) return "AI 返回为空";
        if (contentType != null && contentType.contains("text/html") || t.startsWith("<"))
            return "AI 端点返回 HTML 页面：ai_base 需要填到版本路径（OpenAI 兼容网关通常是 https://host/v1）";
        try {
            JSONObject o = new JSONObject(t);
            JSONObject err = o.optJSONObject("error");
            if (err != null) return "AI 错误: " + err.optString("message", err.toString());
            if (o.has("object") && "response".equals(o.optString("object"))) return null;
        } catch (Exception ignored) {}
        return null;
    }

    /** a well-formed completion whose content came back null is still a working endpoint */
    static boolean hasChoice(String json) {
        try {
            JSONArray a = new JSONObject(json).optJSONArray("choices");
            return a != null && a.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    static String extractMessage(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray ch = o.optJSONArray("choices");
            if (ch != null && ch.length() > 0) {
                JSONObject m = ch.getJSONObject(0).optJSONObject("message");
                if (m != null) {
                    String c = text(m, "content");
                    if (c != null) return c;
                }
            }
            if (o.has("text")) return o.optString("text");
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private void setState(String s) {
        if (state.equals(s)) return;
        state = s;
        // the dot answers "is the AI reachable?", not "is it generating right now":
        // configured and not last-known-broken = green (HTTP mode has no connection)
        boolean configured = !ConfigStore.get(ctx).aiBase().isEmpty();
        Metrics.get().setAiState(s.equals("down") ? "down" : (configured ? "up" : "idle"));
    }

    private static String abbrev(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    // ---------- history persistence ----------

    private SharedPreferences sp() {
        return ctx.getSharedPreferences("veyra_ai", Context.MODE_PRIVATE);
    }

    private void saveHistory() {
        JSONArray arr = new JSONArray();
        synchronized (LOCK) {
            for (String[] h : HISTORY) {
                JSONArray p = new JSONArray();
                p.put(h[0]);
                p.put(h[1]);
                arr.put(p);
            }
        }
        sp().edit().putString("history", arr.toString()).apply();
    }

    private void saveLog() {
        JSONArray arr = new JSONArray();
        synchronized (LOCK) {
            for (String[] h : LOG) {
                JSONArray p = new JSONArray();
                for (String v : h) p.put(v);
                arr.put(p);
            }
        }
        sp().edit().putString("log", arr.toString()).apply();
    }

    /** Load the persisted transcript (call once after construction, with loadHistory). */
    public void loadLog() {
        String raw = sp().getString("log", "");
        if (raw.isEmpty()) {
            seedLogFromHistory();
            return;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            List<String[]> loaded = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONArray p = arr.getJSONArray(i);
                if (p.length() >= 2) {
                    String[] e = new String[4];
                    for (int k = 0; k < 4; k++) e[k] = p.length() > k ? p.getString(k) : "";
                    loaded.add(e);
                }
            }
            int before = loaded.size();
            loaded.removeIf(this::isStrayCodexRow);
            while (loaded.size() > MAX_LOG_MESSAGES) loaded.remove(0);
            synchronized (LOCK) {
                LOG.clear();
                LOG.addAll(loaded);
            }
            Log.i("AiClient", "loadLog -> " + loaded.size() + " entries"
                    + (before != loaded.size() ? " (dropped " + (before - loaded.size())
                    + " codex rows)" : ""));
        } catch (Exception e) {
            Log.w("AiClient", "log load", e);
        }
    }

    /**
     * Installs that predate the transcript still have their rounds in "history":
     * show them rather than an empty drawer on the first run after an upgrade.
     */
    private void seedLogFromHistory() {
        String raw = sp().getString("history", "");
        if (raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            long old = System.currentTimeMillis() / 1000L;
            List<String[]> seed = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONArray p = arr.getJSONArray(i);
                if (p.length() >= 2)
                    seed.add(new String[]{p.getString(0), p.getString(1), "",
                            Long.toString(old)});
            }
            while (seed.size() > MAX_LOG_MESSAGES) seed.remove(0);
            synchronized (LOCK) {
                LOG.clear();
                LOG.addAll(seed);
            }
            saveLog();
            Log.i("AiClient", "log seeded from history: " + seed.size());
        } catch (Exception ignored) {}
    }

    /** Load persisted history (call once after construction). */
    public void loadHistory() {
        String raw = sp().getString("history", "");
        Log.i("AiClient", "loadHistory raw=" + raw.length() + "B inMemory=" + HISTORY.size());
        if (raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            List<String[]> loaded = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONArray p = arr.getJSONArray(i);
                if (p.length() >= 2) loaded.add(new String[]{p.getString(0), p.getString(1)});
            }
            while (loaded.size() > MAX_ROUNDS * 2) loaded.remove(0);
            synchronized (LOCK) {
                HISTORY.clear();
                HISTORY.addAll(loaded);
            }
            Log.i("AiClient", "loadHistory -> " + loaded.size() + " entries");
        } catch (Exception e) {
            Log.w("AiClient", "history load", e);
        }
    }
}
