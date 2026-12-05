import java.nio.file.*;
import java.util.*;

/** Fetches N feed pages and writes each body to page-<n>.json for offline scanning. */
public final class PagesDump {
    public static void main(String[] args) throws Exception {
        int pages = args.length > 0 ? Integer.parseInt(args[0]) : 12;
        Map<String, String> jar = new LinkedHashMap<>();
        HostSweep.register(jar);
        int saved = 0;
        for (int i = 0; i < pages; i++) {
            HostSweep.Resp r = HostSweep.fetch(
                    HostSweep.BASE + "/aweme/v1/web/tab/feed/?"
                            + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                            + "&version_code=170400&version_name=17.4.0&platform=PC"
                            + "&count=12&refresh_index=" + (2 + i), jar, true);
            if (r.body == null || r.body.length() < 512) {
                System.out.println("page " + i + " status=" + r.status + " len=" + r.len);
                continue;
            }
            Files.writeString(Paths.get("page-" + i + ".json"), r.body);
            saved++;
            System.out.println("page " + i + " len=" + r.len);
            Thread.sleep(300);
        }
        System.out.println("saved " + saved + " pages");
    }
}
