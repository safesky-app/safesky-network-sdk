import app.safesky.network.AircraftType;
import app.safesky.network.Position;
import app.safesky.network.RefusedException;
import app.safesky.network.SafeSkyNetworkClient;
import app.safesky.network.SendResult;
import app.safesky.network.Status;
import app.safesky.network.TrafficItem;
import app.safesky.network.Transport;
import app.safesky.network.UdpLayout;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Flies a demo circuit against the SafeSky Network API sandbox.
 *
 * <p>A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
 * the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
 * descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
 * turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
 * take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
 *
 * <pre>
 * mvn -q package -DskipTests
 * export SAFESKY_NETWORK_KEY=ssn_test_...
 * java -cp target/classes examples/DemoCircuit.java
 * java -cp target/classes examples/DemoCircuit.java --fault knots       # see the check catch a wrong unit
 * </pre>
 *
 * <p>The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can
 * read the check, and never lets them be used for a submission, which needs flights of your own integration (API
 * specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
 * a second per aircraft.
 *
 * <p>The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other aircraft. The route is
 * shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.
 */
public class DemoCircuit {

    static final double EARTH_RADIUS = 6371000.0;
    static final double NOTICE_SECONDS = 10; // the landing notice: GROUNDED positions after the landing, then nothing
    static final double CLIMB_RATE = 3; // metres per second, up and down
    static final String[] FAULTS = {"knots", "feet", "fpm", "ellipsoid", "jump", "new-id"};
    static final String[] TRANSPORTS = {"udp", "https"};
    static final String CALL_SIGN = "DEMO"; // marks a demo flight for the technical check: scored, never used for a submission

    // The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as
    // a whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
    // everywhere or nowhere.
    static final double[][] ROUTE = {
            {0, 0}, {2000, 0}, {5500, -2500}, {8000, 2500}, {4500, 6000}, {1500, 1500}, {-1500, 1500}, {-1500, 0}, {0, 0},
    };
    static final double TURN_RATE = 3 * Math.PI / 180; // a rate one turn, radians per second

    static final String[][] OPTIONS = {
            {"key", null, "a sandbox key, ssn_test_... (default: SAFESKY_NETWORK_KEY)"},
            {"lat", "50.56814", "airfield latitude, degrees (Baisy-Thy EBBY)"},
            {"lng", "4.435219", "airfield longitude, degrees"},
            {"elevation", "160", "airfield elevation, metres AMSL (above mean sea level)"},
            {"heading", "250", "take off and landing heading, degrees true"},
            {"height", "400", "height of the tour above the airfield, metres"},
            {"speed", "30", "ground speed in the air, metres per second"},
            {"minutes", "16", "time in the air, the route scaled to it"},
            {"interval", "1", "seconds between two positions (1 at least)"},
            {"id", "demo-circuit-1", "your identifier for the aircraft"},
            {"type", "MOTORPLANE", "aircraft type, for example GLIDER or PARA_GLIDER"},
            {"fault", "", "reproduce one classic mistake: " + String.join(", ", FAULTS)},
            {"transport", "udp", "udp, as an app on board sends; https for a desk test"},
            {"layout", "binary", "UDP layout, binary or text"},
    };

    /** The point {@code distance} metres away from (lat, lng) on {@code bearing} degrees. */
    static double[] destination(double lat, double lng, double bearing, double distance) {
        double d = distance / EARTH_RADIUS;
        double b = Math.toRadians(bearing);
        double p1 = Math.toRadians(lat);
        double l1 = Math.toRadians(lng);
        double p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(b));
        double l2 = l1 + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(p1), Math.cos(d) - Math.sin(p1) * Math.sin(p2));
        return new double[] {Math.toDegrees(p2), ((Math.toDegrees(l2) + 540) % 360) - 180};
    }

    /** Initial bearing from the first point to the second, degrees clockwise from true north. */
    static double bearing(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    /** What the aircraft reports at one instant, before any fault. */
    static final class Sample {
        String id;
        double latitude;
        double longitude;
        double altitude;
        double groundSpeed;
        double course;
        double verticalRate;
        Status status;
        /** Seconds since take off, or -1 on the ground. */
        double airborneSeconds;
    }

    /** One piece of the flown route: a straight line from (f, l) along (uf, ul), or an arc of the turn radius. */
    static final class Segment {
        double length;
        boolean line;
        double f;
        double l;
        double uf;
        double ul;
        /** The arc's centre (cf, cl), its starting angle and its sign: 1 turning left, -1 turning right. */
        double cf;
        double cl;
        double start;
        double sign;
    }

    /** The route flown at {@code speed} for about {@code airborneSeconds}: its length and the point (f, l) at a distance along it. */
    static final class Route {
        final List<Segment> segments = new ArrayList<>();
        final double radius;
        final double length;

        Route(double airborneSeconds, double speed) {
            int n = ROUTE.length - 1;
            double[] legs = new double[n];
            double[][] units = new double[n][];
            for (int i = 0; i < n; i++) {
                double df = ROUTE[i + 1][0] - ROUTE[i][0];
                double dl = ROUTE[i + 1][1] - ROUTE[i][1];
                legs[i] = Math.hypot(df, dl);
                units[i] = new double[] {df / legs[i], dl / legs[i]};
            }
            // The signed turn at each inner point, left positive.
            double[] turns = new double[n - 1];
            for (int i = 0; i < turns.length; i++) {
                double[] a = units[i];
                double[] b = units[i + 1];
                turns[i] = Math.atan2(a[0] * b[1] - a[1] * b[0], a[0] * b[0] + a[1] * b[1]);
            }
            double p = 0;
            for (double len : legs) {
                p += len;
            }
            double g = 0;
            for (double d : turns) {
                g += 2 * Math.tan(Math.abs(d) / 2) - Math.abs(d);
            }
            double f = Double.POSITIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                f = Math.min(f, legs[i] / (half(turns, i - 1) + half(turns, i)));
            }
            // Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two
            // turns, otherwise the largest radius they hold.
            double want = airborneSeconds * speed;
            double r0 = speed / TURN_RATE;
            double k = (want + r0 * g) / p;
            double r = r0;
            if (r0 > k * f) {
                k = want / (p - f * g);
                r = k * f;
            }
            radius = r;
            double[] cursor = {0, 0};
            for (int i = 0; i < n; i++) {
                double[] v = {ROUTE[i + 1][0] * k, ROUTE[i + 1][1] * k};
                double[] a = units[i];
                double t = r * half(turns, i);
                double[] t1 = {v[0] - a[0] * t, v[1] - a[1] * t};
                Segment line = new Segment();
                line.length = Math.hypot(t1[0] - cursor[0], t1[1] - cursor[1]);
                line.line = true;
                line.f = cursor[0];
                line.l = cursor[1];
                line.uf = a[0];
                line.ul = a[1];
                segments.add(line);
                if (i == turns.length) {
                    break;
                }
                double d = turns[i];
                double sign = Math.signum(d);
                double[] b = units[i + 1];
                Segment arc = new Segment();
                arc.length = r * Math.abs(d);
                arc.cf = t1[0] - sign * a[1] * r;
                arc.cl = t1[1] + sign * a[0] * r;
                arc.start = Math.atan2(t1[1] - arc.cl, t1[0] - arc.cf);
                arc.sign = sign;
                segments.add(arc);
                cursor = new double[] {v[0] + b[0] * t, v[1] + b[1] * t};
            }
            double total = 0;
            for (Segment s : segments) {
                total += s.length;
            }
            length = total;
        }

        static double half(double[] turns, int i) {
            return i >= 0 && i < turns.length ? Math.tan(Math.abs(turns[i]) / 2) : 0;
        }

        double[] at(double distance) {
            double s = distance;
            for (int n = 0; n < segments.size(); n++) {
                Segment g = segments.get(n);
                if (s <= g.length || n == segments.size() - 1) {
                    if (g.line) {
                        return new double[] {g.f + g.uf * s, g.l + g.ul * s};
                    }
                    double th = g.start + g.sign * s / radius;
                    return new double[] {g.cf + radius * Math.cos(th), g.cl + radius * Math.sin(th)};
                }
                s -= g.length;
            }
            return new double[] {0, 0};
        }
    }

    /**
     * The flight as a function of the time since the first position, in seconds: what the aircraft reports before
     * any fault. It takes off from the airfield, flies the route and lands where it took off.
     */
    static final class Circuit {
        final double lat;
        final double lng;
        final double elevation;
        final double heading;
        final double height;
        final double speed;
        final Route route;
        final double airborne;
        final double climb;
        final double total;

        Circuit(double lat, double lng, double elevation, double heading, double height, double speed, double minutes) {
            this.lat = lat;
            this.lng = lng;
            this.elevation = elevation;
            this.heading = heading;
            this.height = height;
            this.speed = speed;
            route = new Route(minutes * 60, speed);
            airborne = route.length / speed;
            climb = height / CLIMB_RATE;
            // Nothing before take off: the first position is the first airborne one. After the landing, the landing
            // notice.
            total = airborne + NOTICE_SECONDS;
        }

        double[] at(double tau) {
            double[] fl = route.at(Math.min(route.length, speed * tau));
            return destination(lat, lng, heading - Math.toDegrees(Math.atan2(fl[1], fl[0])), Math.hypot(fl[0], fl[1]));
        }

        Sample sample(double t) {
            Sample s = new Sample();
            if (t > airborne) {
                s.latitude = lat;
                s.longitude = lng;
                s.altitude = elevation;
                s.groundSpeed = 0;
                s.course = 0;
                s.verticalRate = 0;
                s.status = Status.GROUNDED;
                s.airborneSeconds = -1;
                return s;
            }
            double tau = t;
            double[] here = at(tau);
            // The course looks one second ahead, or one second back at the end of the route.
            double[] from = tau + 1 <= airborne ? here : at(tau - 1);
            double[] to = tau + 1 <= airborne ? at(tau + 1) : here;
            s.latitude = here[0];
            s.longitude = here[1];
            if (tau < climb) {
                s.altitude = elevation + CLIMB_RATE * tau;
                s.verticalRate = CLIMB_RATE;
            } else if (tau > airborne - climb) {
                s.altitude = elevation + CLIMB_RATE * (airborne - tau);
                s.verticalRate = -CLIMB_RATE;
            } else {
                s.altitude = elevation + height;
                s.verticalRate = 0;
            }
            s.groundSpeed = speed;
            s.course = bearing(from[0], from[1], to[0], to[1]);
            s.status = Status.AIRBORNE;
            s.airborneSeconds = tau;
            return s;
        }
    }

    /** One classic mistake, applied to what the aircraft reports (API specification 4.7). */
    static Sample applyFault(String fault, Sample s, String id, double t, Circuit circuit) {
        s.id = id;
        if (fault.equals("knots")) {
            s.groundSpeed *= 1.944;
        }
        if (fault.equals("feet")) {
            s.altitude *= 3.281;
        }
        if (fault.equals("ellipsoid")) {
            s.altitude += 45;
        }
        if (fault.equals("fpm")) {
            s.verticalRate *= 196.85;
        }
        if (fault.equals("jump") && s.airborneSeconds > 0 && Math.round(s.airborneSeconds) % 120 == 0) {
            double[] east = destination(s.latitude, s.longitude, 90, 2000);
            s.latitude = east[0];
            s.longitude = east[1];
        }
        // A device that regenerates its id halfway keeps the new one until it is switched off.
        if (fault.equals("new-id") && t > circuit.airborne / 2) {
            s.id = id + "-2";
        }
        return s;
    }

    static void usage() {
        System.out.println("usage: DemoCircuit [--option value]...");
        System.out.println();
        System.out.println("Fly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,");
        System.out.println("a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.");
        System.out.println();
        for (String[] o : OPTIONS) {
            System.out.printf(Locale.ROOT, "  --%-10s %s%s%n", o[0], o[2],
                    o[1] != null && !o[1].isEmpty() && !o[0].equals("key") ? " (default: " + o[1] + ")" : "");
        }
        System.out.println("  --help       show this help");
    }

    static double tenth(double x) {
        return Math.round(x * 10) / 10.0;
    }

    public static void main(String[] argv) throws InterruptedException {
        System.exit(run(argv));
    }

    static int run(String[] argv) throws InterruptedException {
        Map<String, String> args = new LinkedHashMap<>();
        for (String[] o : OPTIONS) {
            args.put(o[0], o[1]);
        }
        args.put("key", System.getenv("SAFESKY_NETWORK_KEY"));
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            if (a.equals("--help") || a.equals("-h")) {
                usage();
                return 0;
            }
            String name;
            String value;
            if (a.startsWith("--") && a.contains("=")) {
                name = a.substring(2, a.indexOf('='));
                value = a.substring(a.indexOf('=') + 1);
            } else if (a.startsWith("--") && i + 1 < argv.length) {
                name = a.substring(2);
                value = argv[++i];
            } else {
                System.err.println("unexpected argument: " + a);
                usage();
                return 2;
            }
            if (!args.containsKey(name)) {
                System.err.println("unknown option: --" + name);
                usage();
                return 2;
            }
            args.put(name, value);
        }

        String key = args.get("key");
        if (key == null || !key.startsWith("ssn_test_")) {
            System.err.println("Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.");
            return 2;
        }
        double lat;
        double lng;
        double elevation;
        double heading;
        double height;
        double speed;
        double minutes;
        double interval;
        AircraftType type;
        UdpLayout layout;
        try {
            lat = Double.parseDouble(args.get("lat"));
            lng = Double.parseDouble(args.get("lng"));
            elevation = Double.parseDouble(args.get("elevation"));
            heading = Double.parseDouble(args.get("heading"));
            height = Double.parseDouble(args.get("height"));
            speed = Double.parseDouble(args.get("speed"));
            minutes = Double.parseDouble(args.get("minutes"));
            interval = Double.parseDouble(args.get("interval"));
            type = AircraftType.valueOf(args.get("type").toUpperCase(Locale.ROOT));
            layout = UdpLayout.valueOf(args.get("layout").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            System.err.println("Wrong option value: " + e.getMessage());
            return 2;
        }
        String fault = args.get("fault");
        if (!fault.isEmpty() && !Arrays.asList(FAULTS).contains(fault)) {
            System.err.println("--fault: one of " + String.join(", ", FAULTS));
            return 2;
        }
        String transport = args.get("transport");
        if (transport.equals("auto")) {
            System.err.println("--transport auto is retired: an app on board publishes over UDP only (the default); https is for a desk test.");
            return 2;
        }
        if (!Arrays.asList(TRANSPORTS).contains(transport)) {
            System.err.println("--transport: udp or https");
            return 2;
        }
        if (speed <= 0 || minutes <= 0) {
            System.err.println("--speed and --minutes: above 0.");
            return 2;
        }
        if (interval < 1) {
            System.err.println("--interval: 1 second at least, the cadence the API accepts per aircraft.");
            return 2;
        }
        String id = args.get("id");

        Circuit circuit = new Circuit(lat, lng, elevation, heading, height, speed, minutes);
        long startedAt = System.currentTimeMillis();
        int sent = 0;
        DateTimeFormatter clock = DateTimeFormatter.ofPattern("HH:mm:ss");
        Transport via = transport.equals("https") ? Transport.HTTPS : Transport.UDP;
        try (SafeSkyNetworkClient client = SafeSkyNetworkClient.builder(key).transport(via).udpLayout(layout)
                .build()) {
            System.out.println("Flying " + Math.round(circuit.airborne / 60) + " minutes from " + lat + ", " + lng
                    + " (" + args.get("elevation") + " m) as " + id + " over "
                    + transport.toUpperCase(Locale.ROOT)
                    + (transport.equals("https") ? "" : " (" + layout.name().toLowerCase(Locale.ROOT) + ")")
                    + (fault.isEmpty() ? "" : ", with the fault \"" + fault + "\"") + ".");
            for (int step = 0; ; step++) {
                double t = step * interval;
                if (t > circuit.total) {
                    break;
                }
                Sample p = applyFault(fault, circuit.sample(t), id, t, circuit);
                Position position = Position.builder()
                        .id(p.id)
                        .latitude(p.latitude)
                        .longitude(p.longitude)
                        .altitude(Math.round(p.altitude))
                        .groundSpeed(tenth(p.groundSpeed))
                        .course(tenth(p.course))
                        .aircraftType(type)
                        .status(p.status)
                        .verticalRate(tenth(p.verticalRate))
                        .callSign(CALL_SIGN)
                        .lastUpdate(System.currentTimeMillis() / 1000)
                        .build();
                SendResult result;
                try {
                    result = client.sendPosition(position, via);
                } catch (RefusedException e) {
                    System.err.println("Refused: " + e.reason() + " (" + e.field() + "): " + e.refusal().message());
                    return 1;
                }
                sent++;
                TrafficItem nearest = null;
                for (TrafficItem item : result.traffic()) {
                    if (item.distance() != null && (nearest == null || item.distance() < nearest.distance())) {
                        nearest = item;
                    }
                }
                String state = result.accepted() == null
                        ? "no answer (link " + (result.link() == null ? "unknown" : result.link().state().name().toLowerCase(Locale.ROOT)) + ")"
                        : result.traffic().size() + " aircraft around";
                if (nearest != null) {
                    state += String.format(Locale.ROOT, ", nearest %s at %.1f km",
                            nearest.callSign() != null ? nearest.callSign() : nearest.id(), nearest.distance() / 1000.0);
                }
                System.out.printf(Locale.ROOT, "%s %-8s %.5f %.5f %d m %s%n", LocalTime.now().format(clock),
                        position.status().name().toLowerCase(Locale.ROOT), position.latitude(), position.longitude(),
                        Math.round(position.altitude()), state);
                // Stay on the planned clock, whatever a request took.
                long wait = startedAt + Math.round((step + 1) * interval * 1000) - System.currentTimeMillis();
                if (wait > 0) {
                    Thread.sleep(wait);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 2;
        }
        System.out.println("Landed after " + sent + " positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.");
        return 0;
    }
}
