import java.util.*;

/** One identity, several feed requests: is the play host stable per identity? */
public final class SameId {
    public static void main(String[] args) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HostSweep.register(jar);
        System.out.println("identity=" + jar.keySet());
        HostSweep.Resp first = HostSweep.fetch(
                HostSweep.BASE + "/aweme/v1/web/tab/feed/?"
                        + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                        + "&version_code=170400&version_name=17.4.0&platform=PC"
                        + "&count=12&refresh_index=2", jar, true);
        List<String[]> p = HostSweep.plays(first.body, 3);
        System.out.println("r0 " + hostOf(p));

        for (int i = 1; i <= 5; i++) {
            HostSweep.Resp r = HostSweep.fetch(
                    HostSweep.BASE + "/aweme/v1/web/tab/feed/?"
                            + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                            + "&version_code=170400&version_name=17.4.0&platform=PC"
                            + "&count=12&refresh_index=" + (2 + i), jar, true);
            System.out.println("r" + i + " " + hostOf(HostSweep.plays(r.body, 3)));
            Thread.sleep(400);
        }
    }

    static String hostOf(List<String[]> p) {
        Set<String> h = new LinkedHashSet<>();
        for (String[] x : p) h.add(x[1].split("/")[2]);
        return h.toString();
    }
}
