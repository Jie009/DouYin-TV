import org.json.*;

import java.util.*;

/**
 * Precisely locates /play/dash/ URLs inside AUDIO subtrees (bit_rate_audio,
 * bit_rate_audio_list, audio) - not the video bit_rate array. Prints the JSON
 * path so the shape can be reproduced in a unit test.
 */
public final class AudioDashScan {
    public static void main(String[] args) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HostSweep.register(jar);
        int found = 0;
        for (int round = 0; round < 10 && found < 4; round++) {
            HostSweep.Resp r = HostSweep.fetch(
                    HostSweep.BASE + "/aweme/v1/web/tab/feed/?"
                            + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                            + "&version_code=170400&version_name=17.4.0&platform=PC"
                            + "&count=12&refresh_index=" + (2 + round), jar, true);
            if (r.body == null || r.body.length() < 512) continue;
            JSONArray items = new JSONObject(r.body).optJSONArray("aweme_list");
            if (items == null) continue;
            for (int i = 0; i < items.length() && found < 4; i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                JSONObject v = it.optJSONObject("video");
                if (v == null) continue;
                String id = it.optString("aweme_id", "?");
                for (String key : new String[]{"bit_rate_audio", "bit_rate_audio_list", "audio"}) {
                    if (v.has(key)) walk(v.opt(key), key, id, found);
                }
                found += lastFound;
                lastFound = 0;
            }
        }
        System.out.println("done, found=" + found);
    }

    static int lastFound = 0;

    static void walk(Object n, String path, String id, int already) {
        if (n instanceof JSONObject) {
            JSONObject o = (JSONObject) n;
            for (Iterator<String> k = o.keys(); k.hasNext(); ) {
                String key = k.next();
                Object val = o.opt(key);
                if (val instanceof String && ((String) val).contains("/play/dash/")) {
                    System.out.println("AUDIO-DASH aweme=" + id + " path=" + path + "." + key);
                    System.out.println("   " + ((String) val).substring(0,
                            Math.min(180, ((String) val).length())));
                    lastFound++;
                } else {
                    walk(val, path + "." + key, id, already);
                }
            }
        } else if (n instanceof JSONArray) {
            JSONArray a = (JSONArray) n;
            for (int i = 0; i < a.length(); i++) walk(a.opt(i), path + "[" + i + "]", id, already);
        }
    }
}
