package com.veyra.pen;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import org.json.JSONArray;

/**
 * All user-facing settings. Endpoint fields default to EMPTY on purpose
 * (no hardcoded IPs); the Web page is the single entry point for values.
 */
public class ConfigStore {

    public static final String DEF_TTS_VOICE = "news-female";

    /**
     * Stands in for a secret in GET /api/config when the caller is not
     * authenticated. Sending it back on POST means "keep what is stored";
     * an empty string still clears the field.
     */
    public static final String REDACTED = "********";

    public static boolean isRedacted(String v) {
        return REDACTED.equals(v);
    }

    /** Secrets must never leave the device without a validated user+password. */
    public static boolean isSecret(String key) {
        return "ai_key".equals(key) || "web_pass".equals(key);
    }

    private static volatile ConfigStore instance;
    private final SharedPreferences sp;

    public static ConfigStore get(Context ctx) {
        if (instance == null) {
            synchronized (ConfigStore.class) {
                if (instance == null) {
                    instance = new ConfigStore(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private ConfigStore(Context ctx) {
        sp = ctx.getSharedPreferences("veyra", Context.MODE_PRIVATE);
        VeyraDns.update(sp.getString("dns_override", ""));
    }

    public String asrBase()    { return sp.getString("asr_base", ""); }
    public String ttsBase()    { return sp.getString("tts_base", ""); }
    /**
     * Voice transport. "ws" = the self-hosted protocol (2080ti voice-server / cosy-vllm),
     * "http" = OpenAI-compatible endpoints on any gateway (New API: whisper-1 / tts-1) -
     * the no-GPU path: POST {base}/audio/transcriptions and {base}/audio/speech,
     * authenticated with the same ai_key.
     */
    public String asrMode()    { return sp.getString("asr_mode", "ws"); }
    public String ttsMode()    { return sp.getString("tts_mode", "ws"); }
    public String asrModel()   { return sp.getString("asr_model", "whisper-1"); }
    public String ttsModel()   { return sp.getString("tts_model", "tts-1"); }
    public String aiBase()     { return sp.getString("ai_base", ""); }
    public String aiModel()    { return sp.getString("ai_model", ""); }
    public String aiKey()      { return sp.getString("ai_key", ""); }
    /** "host=ip" lines: pin an address when the network's DNS lies (fake-ip proxy) */
    public String dnsOverride(){ return sp.getString("dns_override", ""); }
    public String ttsVoice()   { return sp.getString("tts_voice", DEF_TTS_VOICE); }
    public float  ttsSpeed()   { return sp.getFloat("tts_speed", 1.0f); }
    public boolean autoTts()   { return sp.getBoolean("auto_tts", true); }
    public int    webPort()    { return sp.getInt("web_port", 8080); }
    /** Empty = no auth (LAN only). Non-empty = HTTP Basic password for the Web page. */
    public String webPass()    { return sp.getString("web_pass", ""); }
    public String aiApi()      { return sp.getString("ai_api", "chat"); }
    /**
     * SSE streaming for /chat/completions. DeepSeek-style gateways (New API) often
     * answer without streaming, so the default here is off: stream=false in the
     * request body and one JSON answer back. Turn on only when the endpoint speaks SSE.
     */
    public boolean aiStream()   { return sp.getBoolean("ai_stream", false); }
    /** Thinking intensity: default (leave the endpoint alone) | none | minimal | low | medium | high | xhigh. */
    public String aiReasoning(){ return sp.getString("ai_reasoning", "default"); }
    /** Optional persona/instruction prefix for every AI round; empty = built-in only. */
    public String aiSystem()   { return sp.getString("ai_system", ""); }
    public boolean mcpEnabled(){ return sp.getBoolean("mcp_enabled", false); }
    public String mcpServers() { return sp.getString("mcp_servers", ""); }
    public int    mcpMaxCalls(){ return sp.getInt("mcp_max_calls", 2); }
    /**
     * Intent routing for the MCP catalog: only the tool groups the question could need are
     * advertised. 119 tools = 13.7k prompt tokens *per round* and the model more often picks
     * a wrong one; 30 = 6.8k. Off = always send the whole catalog.
     */
    public boolean aiRouteTools(){ return sp.getBoolean("ai_route_tools", true); }
    /** Pre-read the Nocturne memory once and put it in the prompt: identity / "之前说过什么"
     *  then costs zero tool rounds (measured 2026-12-16: those reads cost 2 rounds ≈ 10 s). */
    public boolean memPrefetch(){ return sp.getBoolean("mem_prefetch", true); }
    /** Short spoken line while tools run, so a 15 s turn never feels like a dead pen. */
    public boolean aiFillers(){  return sp.getBoolean("ai_fillers",  true); }
    public String aecMode()    { return sp.getString("aec_mode", "sw"); }
    public String asrSource()  { return sp.getString("asr_source", "mic"); }
    /** Software capture gain: "auto" (AGC, default) or "off". */
    public String asrAgc()     { return sp.getString("asr_agc", "auto"); }
    public int    asrPrerollMs(){ return sp.getInt("asr_preroll_ms", 150); }
    /**
     * Experiment switch: hold a silent output stream open while the mic captures. Changed
     * nothing on this board (the HAL keeps feeding the same route either way), so it is
     * off - see docs/device-TS500.md, 2026-12-16.
     */
    public boolean micWarm()   { return sp.getBoolean("mic_warm", false); }
    /**
     * Experiment switch: re-assert "Capture MIC Path = Main Mic" with tinymix at the start
     * of every take. An unprivileged app cannot open /dev/snd/controlC0 (root:audio 0660)
     * so this can only fail here; the boot reset is init's job (/system/etc/init/veyra.rc).
     */
    public boolean micPath()   { return sp.getBoolean("mic_path", false); }
    /**
     * Where the microphone samples come from. "android" = AudioRecord, and that is the
     * working path: the mic hangs off the PDM input (card 0 device 1) which is exactly what
     * the vendor HAL feeds the framework - measured 2026-12-16 at 8k/16k/22.05k/24k/44.1k/
     * 48k, mono and stereo alike, rms 700-1100 and peak ~27k on speech. "alsa" = the root
     * helper (tools/micd.sh) captures card0/dev1 directly; "auto" tries alsa then falls
     * back. card0/dev0 (rk817 I2S capture) is unwired on this unit: flat ~220 code floor.
     */
    public String asrCapture() { return sp.getString("asr_capture", "android"); }
    /** Silence endpointing window; 0 = off (release of the talk key ends the utterance). */
    public int    asrVadMs()   { return sp.getInt("asr_vad_ms", 900); }
    /**
     * Call mode ("打电话"): the mic stays open, one continuous conversation.
     * Off by default now: with a non-streaming gateway the natural loop is one
     * question, one answer (hold 203 -> speak -> release/silence -> AI -> spoken answer).
     */
    public boolean callMode()  { return sp.getBoolean("call_mode", false); }
    /** Silence that closes one turn in call mode; shorter than asr_vad_ms so turns feel quick. */
    public int    callVadMs()  { return sp.getInt("call_vad_ms", 600); }
    /**
     * How long steady speech must last before it may interrupt the speaker.
     * 0 (default) = acoustic barge-in off: on this hardware the microphone hears the speaker
     * as loudly as a person, so cutting in is done with the talk key instead.
     */
    public int    callBargeMs(){ return sp.getInt("call_barge_ms", 0); }

    /** unknown values fall back to "default" so a typo cannot break every AI request */
    public static String normReasoning(String v) {
        String t = v == null ? "" : v.trim().toLowerCase();
        switch (t) {
            case "none": case "minimal": case "low":
            case "medium": case "high": case "xhigh": case "default":
                return t;
            default:
                return "default";
        }
    }

    public void set(String key, String value) {
        if (key == null) return;
        switch (key) {
            case "asr_base":
            case "tts_base":
            case "ai_base":
            case "ai_model":
            case "ai_key":
            case "tts_voice":
            case "asr_mode":
            case "tts_mode":
            case "asr_model":
            case "tts_model":
            case "ai_api":
            case "aec_mode":
            case "asr_source":
            case "asr_agc":
            case "asr_capture":
                sp.edit().putString(key, value == null ? "" : value.trim()).apply();
                break;
            case "dns_override":
                sp.edit().putString(key, value == null ? "" : value.trim()).apply();
                VeyraDns.update(value);
                break;
            case "tts_speed":
                try {
                    float v = Float.parseFloat(value);
                    if (v < 0.5f) v = 0.5f;
                    if (v > 2.0f) v = 2.0f;
                    sp.edit().putFloat(key, v).apply();
                } catch (NumberFormatException ignored) {}
                break;
            case "ai_system":
                String sys = value == null ? "" : value.trim();
                if (sys.length() > 4000) sys = sys.substring(0, 4000);
                sp.edit().putString(key, sys).apply();
                break;
            case "ai_reasoning":
                sp.edit().putString(key, normReasoning(value)).apply();
                break;
            case "mcp_servers":
                sp.edit().putString(key, value == null ? "" : value.trim()).apply();
                break;
            case "mcp_enabled":
            case "ai_route_tools":
            case "mem_prefetch":
            case "ai_fillers":
                sp.edit().putBoolean(key, "1".equals(value) || "true".equalsIgnoreCase(value)).apply();
                break;
            case "auto_tts":
            case "ai_stream":
            case "call_mode":
            case "mic_warm":
            case "mic_path":
                sp.edit().putBoolean(key, "1".equals(value) || "true".equalsIgnoreCase(value)).apply();
                break;
            case "call_vad_ms":
                try {
                    int v = Integer.parseInt(value);
                    if (v < 120) v = 120;
                    if (v > 4000) v = 4000;
                    sp.edit().putInt(key, v).apply();
                } catch (NumberFormatException ignored) {}
                break;
            case "call_barge_ms":
                try {
                    int v = Integer.parseInt(value);
                    if (v > 0 && v < 120) v = 120;      // any non-zero value enables barge-in
                    if (v > 4000) v = 4000;
                    sp.edit().putInt(key, v).apply();
                } catch (NumberFormatException ignored) {}
                break;
            case "mcp_max_calls":
            case "asr_preroll_ms":
                try {
                    int v = Integer.parseInt(value);
                    if (v >= 0 && v <= 2000) sp.edit().putInt(key, v).apply();
                } catch (NumberFormatException ignored) {}
                break;
            case "asr_vad_ms":
                try {
                    int v = Integer.parseInt(value);
                    if (v < 0) v = 0;
                    if (v > 8000) v = 8000;
                    sp.edit().putInt(key, v).apply();
                } catch (NumberFormatException ignored) {}
                break;
            case "web_pass":
                sp.edit().putString(key, value == null ? "" : value.trim()).apply();
                break;
            case "web_port":
                try {
                    int v = Integer.parseInt(value);
                    if (v >= 1024 && v <= 65535) sp.edit().putInt(key, v).apply();
                } catch (NumberFormatException ignored) {}
                break;
        }
    }

    // ---------------- MCP secrets ----------------
    // MCP endpoints use bearer tokens; a token is a secret just like ai_key, and
    // an Authorization header stuffed into "headers" is treated the same way.

    private static boolean isAuthHeader(String k) {
        return k != null && "authorization".equals(k.trim().toLowerCase(java.util.Locale.US));
    }

    /** Authorization value inside a header blob ("k:v;k:v" or JSON object); null if absent. */
    static String authValueOf(String headers) {
        String t = headers == null ? "" : headers.trim();
        if (t.isEmpty()) return null;
        if (t.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(t);
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (isAuthHeader(k)) return o.optString(k);
                }
            } catch (Exception ignored) {}
            return null;
        }
        for (String line : t.split("[;\\n]")) {
            int c = line.indexOf(':');
            if (c > 0 && isAuthHeader(line.substring(0, c))) return line.substring(c + 1).trim();
        }
        return null;
    }

    /** Replace / add (or, when value is null, drop) the Authorization entry in place. */
    static String setAuthValue(String headers, String value) {
        String t = headers == null ? "" : headers.trim();
        if (t.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(t);
                String have = null;
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (isAuthHeader(k)) have = k;
                }
                if (have == null) {
                    if (value != null) o.put("Authorization", value);
                } else if (value == null) {
                    JSONObject kept = new JSONObject();
                    java.util.Iterator<String> it2 = o.keys();
                    while (it2.hasNext()) {
                        String k = it2.next();
                        if (!isAuthHeader(k)) kept.put(k, o.opt(k));
                    }
                    return kept.toString();
                } else {
                    o.put(have, value);
                }
                return o.toString();
            } catch (Exception ignored) {
                return headers;
            }
        }
        StringBuilder sb = new StringBuilder();
        boolean hit = false;
        for (String line : t.split("[;\\n]")) {
            String p = line.trim();
            if (p.isEmpty()) continue;
            int c = p.indexOf(':');
            if (c > 0 && isAuthHeader(p.substring(0, c))) {
                hit = true;
                if (value == null) continue;
                p = "Authorization: " + value;
            }
            if (sb.length() > 0) sb.append("; ");
            sb.append(p);
        }
        if (!hit && value != null) {
            if (sb.length() > 0) sb.append("; ");
            sb.append("Authorization: ").append(value);
        }
        return sb.toString();
    }

    /** Every MCP secret (token field + Authorization header) becomes REDACTED. */
    static JSONArray maskMcpServers(JSONArray servers) {
        JSONArray out = new JSONArray();
        try {
            for (int i = 0; i < servers.length(); i++) {
                JSONObject s = servers.optJSONObject(i);
                if (s == null) { out.put(servers.opt(i)); continue; }
                JSONObject c = new JSONObject(s.toString());
                if (!c.optString("token", "").isEmpty()) c.put("token", REDACTED);
                String hdrs = c.optString("headers", "");
                if (authValueOf(hdrs) != null) c.put("headers", setAuthValue(hdrs, REDACTED));
                out.put(c);
            }
        } catch (Exception ignored) {
            return servers;
        }
        return out;
    }

    /**
     * The page echoes REDACTED for secrets it was never shown. Match each incoming
     * server against the stored one (url+name, else position) and put the real
     * token / Authorization back, so saving the page can never wipe them.
     */
    static String mergeMcpSecrets(String incoming, String stored) {
        try {
            JSONArray inc = new JSONArray(incoming == null || incoming.trim().isEmpty() ? "[]" : incoming);
            JSONArray old = new JSONArray(stored == null || stored.trim().isEmpty() ? "[]" : stored);
            JSONArray out = new JSONArray();
            for (int i = 0; i < inc.length(); i++) {
                JSONObject s = inc.optJSONObject(i);
                if (s == null) { out.put(inc.opt(i)); continue; }
                JSONObject c = new JSONObject(s.toString());
                JSONObject ref = matchServer(old, c, i);
                if (ref != null) {
                    if (isRedacted(c.optString("token", "")))
                        c.put("token", ref.optString("token", ""));
                    String hdrs = c.optString("headers", "");
                    if (isRedacted(authValueOf(hdrs)))
                        c.put("headers", setAuthValue(hdrs, authValueOf(ref.optString("headers", ""))));
                }
                out.put(c);
            }
            return out.toString();
        } catch (Exception ignored) {
            return incoming;
        }
    }

    private static JSONObject matchServer(JSONArray arr, JSONObject incoming, int i) {
        String url = incoming.optString("url", "").trim();
        String name = incoming.optString("name", "").trim();
        for (int j = 0; j < arr.length(); j++) {
            JSONObject o = arr.optJSONObject(j);
            if (o != null && o.optString("url", "").trim().equals(url)
                    && o.optString("name", "").trim().equals(name)) return o;
        }
        return arr.optJSONObject(i);
    }

    /**
     * @param reveal true only when the request carried a valid Basic
     *               user+password; otherwise ai_key / web_pass come back as
     *               REDACTED plus *_set / *_masked flags for the UI.
     */
    public JSONObject toJson(boolean reveal) {
        JSONObject o = new JSONObject();
        try {
            String key = aiKey(), pass = webPass();
            boolean maskKey = !reveal && !key.isEmpty();
            boolean maskPass = !reveal && !pass.isEmpty();
            o.put("asr_base", asrBase());
            o.put("tts_base", ttsBase());
            o.put("asr_mode", asrMode());
            o.put("tts_mode", ttsMode());
            o.put("asr_model", asrModel());
            o.put("tts_model", ttsModel());
            o.put("ai_base", aiBase());
            o.put("ai_model", aiModel());
            o.put("ai_key", maskKey ? REDACTED : key);
            o.put("ai_key_set", !key.isEmpty());
            o.put("ai_key_masked", maskKey);
            o.put("dns_override", dnsOverride());
            o.put("tts_voice", ttsVoice());
            o.put("tts_speed", ttsSpeed());
            o.put("auto_tts", autoTts());
            o.put("web_port", webPort());
            o.put("web_pass", maskPass ? REDACTED : pass);
            o.put("web_pass_set", !pass.isEmpty());
            o.put("web_pass_masked", maskPass);
            o.put("ai_api", aiApi());
            o.put("ai_stream", aiStream());
            o.put("ai_reasoning", aiReasoning());
            o.put("ai_system", aiSystem());
            o.put("mcp_enabled", mcpEnabled());
            JSONArray mcp = new JSONArray(mcpServers().isEmpty() ? "[]" : mcpServers());
            o.put("mcp_servers", reveal ? mcp : maskMcpServers(mcp));
            o.put("mcp_max_calls", mcpMaxCalls());
            o.put("ai_route_tools", aiRouteTools());
            o.put("mem_prefetch", memPrefetch());
            o.put("ai_fillers", aiFillers());
            o.put("aec_mode", aecMode());
            o.put("asr_source", asrSource());
            o.put("asr_agc", asrAgc());
            o.put("asr_capture", asrCapture());
            o.put("asr_preroll_ms", asrPrerollMs());
            o.put("asr_vad_ms", asrVadMs());
            o.put("mic_warm", micWarm());
            o.put("mic_path", micPath());
            o.put("call_mode", callMode());
            o.put("call_vad_ms", callVadMs());
            o.put("call_barge_ms", callBargeMs());
        } catch (org.json.JSONException ignored) {}
        return o;
    }
}
