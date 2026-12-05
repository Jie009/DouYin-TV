import java.util.*;

/** Hunt for feed items where an audio field carries a /play/dash/ URL. */
public final class AudioScan {
    public static void main(String[] args) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HostSweep.register(jar);
        int found = 0;
        for (int round = 0; round < 8 && found < 3; round++) {
            HostSweep.Resp r = HostSweep.fetch(
                    HostSweep.BASE + "/aweme/v1/web/tab/feed/?"
                            + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                            + "&version_code=170400&version_name=17.4.0&platform=PC"
                            + "&count=12&refresh_index=" + (2 + round), jar, true);
            if (r.body == null || r.body.length() < 512) continue;
            String[] items = r.body.split("\"aweme_id\":");
            for (int i = 1; i < items.length && found < 3; i++) {
                String item = items[i];
                String id = item.substring(1, Math.min(22, item.length()));
                id = id.replaceAll("\\D.*", "");
                // Any /play/dash/ inside a bit_rate_audio or audio field?
                int ai = item.indexOf("\"bit_rate_audio\"");
                int end = item.indexOf("\"author\"");
                if (ai > 0 && end > ai) {
                    String seg = item.substring(ai, end);
                    if (seg.contains("/aweme/v1/play/dash/")) {
                        System.out.println("ITEM " + id + " has dash url inside bit_rate_audio");
                        int p = seg.indexOf("/aweme/v1/play/dash/");
                        System.out.println("   ctx: " + seg.substring(Math.max(0, p - 160),
                                Math.min(seg.length(), p + 60)).replaceAll("\\s+", " "));
                        found++;
                    }
                }
                // Audio-only check: media-audio path with dash gateway?
                if (item.contains("media-audio") && item.contains("/aweme/v1/play/dash/")) {
                    int p = item.indexOf("/aweme/v1/play/dash/");
                    System.out.println("ITEM " + id + " has BOTH media-audio and dash");
                    System.out.println("   ctx: " + item.substring(Math.max(0, p - 200),
                            Math.min(item.length(), p + 60)).replaceAll("\\s+", " "));
                    found++;
                }
            }
        }
        System.out.println("done, found=" + found);
    }
}
