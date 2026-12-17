import app.safesky.network.AircraftType;
import app.safesky.network.BatchResult;
import app.safesky.network.Position;
import app.safesky.network.RefusedException;
import app.safesky.network.SafeSkyNetworkClient;
import app.safesky.network.SendResult;
import app.safesky.network.TrafficItem;
import app.safesky.network.TrafficResult;
import app.safesky.network.Transport;
import app.safesky.network.UdpLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks the library against the SafeSky Network API sandbox, one line per step, and exits with 1 when anything
 * is unexpected (2 for a missing or non sandbox key).
 *
 * <pre>
 * mvn -o -q package -DskipTests
 * java -cp target/classes examples/LiveCheck.java ssn_test_...
 * SAFESKY_NETWORK_KEY=ssn_test_... java -cp target/classes examples/LiveCheck.java
 * </pre>
 */
public class LiveCheck {

    static final String LANG = "java";
    static final String CALL_SIGN = "SDKTEST";

    interface Step {
        String run() throws Exception;
    }

    static final class Unexpected extends Exception {
        private static final long serialVersionUID = 1L;

        Unexpected(String message) {
            super(message);
        }
    }

    static int failures = 0;

    static void step(String name, Step step) {
        try {
            System.out.println("ok   " + name + ": " + step.run());
        } catch (Exception e) {
            failures++;
            System.out.println("FAIL " + name + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    static Position.Builder pos(String id) {
        return Position.builder().id(id).latitude(50.8798).longitude(4.7005).altitude(450).groundSpeed(42).course(90)
                .aircraftType(AircraftType.MOTORPLANE).callSign(CALL_SIGN);
    }

    static String accepted(SendResult r) throws Unexpected {
        if (!Boolean.TRUE.equals(r.accepted())) {
            throw new Unexpected("accepted=" + r.accepted() + (r.skipped() ? " (skipped)" : ""));
        }
        return "accepted, " + r.traffic().size() + " aircraft around";
    }

    static String refusedForUnits(Step send, String transport) throws Exception {
        try {
            String outcome = send.run();
            throw new Unexpected("not refused over " + transport + " (" + outcome + ")");
        } catch (RefusedException e) {
            if (!"units".equals(e.reason())) {
                throw new Unexpected("refused with " + e.reason() + " instead of units: " + e.getMessage());
            }
            return "refused as expected, " + e.status() + " " + e.reason() + " (" + e.field() + ")";
        }
    }

    public static void main(String[] argv) {
        String key = argv.length > 0 ? argv[0] : System.getenv("SAFESKY_NETWORK_KEY");
        if (key == null || !key.startsWith("ssn_test_")) {
            System.err.println("usage: LiveCheck ssn_test_...   (or set SAFESKY_NETWORK_KEY to a sandbox key)");
            System.exit(2);
        }
        try (SafeSkyNetworkClient c = SafeSkyNetworkClient.builder(key).build();
             SafeSkyNetworkClient text = SafeSkyNetworkClient.builder(key).udpLayout(UdpLayout.TEXT).build()) {
            step("health", () -> {
                Map<String, Object> h = c.health();
                if (!Boolean.TRUE.equals(h.get("ok"))) {
                    throw new Unexpected("not ok: " + h);
                }
                return h.toString();
            });
            step("udp binary", () -> accepted(c.sendPosition(pos(LANG + "-udp-bin").build())));
            step("udp text", () -> accepted(text.sendPosition(pos(LANG + "-udp-txt").latitude(50.8801).build())));
            step("https", () -> {
                SendResult r = c.sendPosition(pos(LANG + "-https").latitude(50.8805).build(), Transport.HTTPS, 5000,
                        null);
                return accepted(r);
            });
            step("batch", () -> {
                List<Position> fleet = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    fleet.add(pos(LANG + "-fleet-" + i).latitude(50.880 + i / 1000.0).build());
                }
                BatchResult b = c.sendPositions(fleet);
                if (b.acceptedCount() != 3 || !b.refused().isEmpty()) {
                    throw new Unexpected(b.acceptedCount() + " accepted, refused " + b.refused());
                }
                return b.acceptedCount() + " accepted, 0 refused";
            });
            Thread.sleep(3000);
            step("traffic around", () -> {
                TrafficResult t = c.getTraffic(50.8798, 4.7005, 3000);
                long ours = 0;
                for (TrafficItem item : t.traffic()) {
                    if (CALL_SIGN.equals(item.callSign())) {
                        ours++;
                    }
                }
                String line = t.traffic().size() + " aircraft, " + ours + " with call sign " + CALL_SIGN
                        + ", limits " + t.limits();
                if (ours == 0) {
                    throw new Unexpected(line);
                }
                return line;
            });
            step("box", () -> c.getTrafficInBox(50.5, 4.0, 51.0, 4.9).traffic().size() + " aircraft");
            step("refusal over https", () -> refusedForUnits(() -> c.sendPosition(
                    pos(LANG + "-refused-https").altitude(99999).build(), Transport.HTTPS).toString(), "https"));
            step("refusal over udp", () -> refusedForUnits(() -> c.sendPosition(
                    pos(LANG + "-refused-udp").altitude(20000).build()).toString(), "udp"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failures++;
        }
        System.out.println(failures == 0 ? "All checks passed." : failures + " check(s) failed.");
        System.exit(failures == 0 ? 0 : 1);
    }
}
