
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/** Machine Monitor backend. Run:  java Main.java   then open http://localhost:8080 */
public class Main {
    static final DateTimeFormatter TF = DateTimeFormatter.ofPattern("HH:mm:ss");
    static final Random RNG = new Random();
    static final Object LOCK = new Object();

    /** corrected = raw * g + o */
    static class Cal {
        double g = 1, o = 0;
        double apply(double raw) { return raw * g + o; }
        boolean active() { return g != 1 || o != 0; }
    }

    static class Machine {
        final String name, line; final double bv, bt;
        double vib, temp; final Cal cv = new Cal(), ct = new Cal();
        String last = "Running"; final Deque<Integer> hist = new ArrayDeque<>();
        Machine(String n, String l, double v, double t) { name = n; line = l; bv = vib = v; bt = temp = t; }
        double v() { return cv.apply(vib); }
        double t() { return ct.apply(temp); }
        int health() { return (int) Math.max(5, Math.min(99, Math.round(100 - v() * 9 - Math.max(0, t() - 45) * 1.1))); }
        String status() { double v = v(), t = t(); return (v >= 5 || t >= 70) ? "Critical" : (v >= 2 || t >= 60) ? "Warning" : "Running"; }
    }

    record Alert(int id, String machine, String level, String msg, String time, boolean[] ack) {}
    record CalEntry(String time, String machine, String sensor, String method, double g, double o) {}

    static final List<Machine> machines = List.of(
        new Machine("Compressor Unit A", "Line 1", 2.4, 62), new Machine("Hydraulic Press B", "Line 1", 3.7, 58),
        new Machine("Conveyor Motor C", "Line 2", 1.5, 49), new Machine("CNC Spindle D", "Line 3", 5.3, 71),
        new Machine("Cooling Pump E", "Line 2", 0.9, 44));
    static final List<Alert> alerts = new ArrayList<>();
    static final List<CalEntry> calLog = new ArrayList<>();
    static boolean demo = false;
    static int alertSeq = 1;

    // ---------- simulation ----------
    static void tick() {
        synchronized (LOCK) {
            if (!demo) return;
            for (Machine m : machines) {
                m.vib = Math.max(0.3, m.vib + (RNG.nextDouble() - .5) * .5 + (m.bv - m.vib) * .1 + (RNG.nextInt(40) == 0 ? 2.5 : 0));
                m.temp = Math.max(30, m.temp + (RNG.nextDouble() - .5) * 2 + (m.bt - m.temp) * .1);
                m.hist.addLast(m.health());
                if (m.hist.size() > 20) m.hist.removeFirst();
                String s = m.status();
                if (!s.equals(m.last) && !s.equals("Running"))
                    alerts.add(0, new Alert(alertSeq++, m.name, s, String.format("Vibration %.1f mm/s, temp %.0f°C", m.v(), m.t()),
                        LocalTime.now().format(TF), new boolean[1]));
                m.last = s;
            }
            while (alerts.size() > 50) alerts.remove(alerts.size() - 1);
        }
    }

    static void setDemo(boolean on) {
        synchronized (LOCK) {
            demo = on;
            if (!on) { alerts.clear(); for (Machine m : machines) { m.vib = m.bv; m.temp = m.bt; m.hist.clear(); m.last = "Running"; } }
        }
    }

    // ---------- JSON ----------
    static String esc(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }
    static String num(double d) { return String.format(Locale.ROOT, "%.4f", d); }
    static String cal(Cal c) { return "{\"g\":" + num(c.g) + ",\"o\":" + num(c.o) + "}"; }

    static String stateJson() {
        synchronized (LOCK) {
            StringBuilder b = new StringBuilder("{\"demo\":" + demo + ",\"machines\":[");
            for (int i = 0; i < machines.size(); i++) {
                Machine m = machines.get(i);
                b.append(i > 0 ? "," : "").append("{\"name\":").append(esc(m.name)).append(",\"line\":").append(esc(m.line))
                 .append(",\"vib\":").append(num(m.v())).append(",\"temp\":").append(num(m.t()))
                 .append(",\"rawVib\":").append(num(m.vib)).append(",\"rawTemp\":").append(num(m.temp))
                 .append(",\"health\":").append(m.health()).append(",\"status\":").append(esc(m.status()))
                 .append(",\"calV\":").append(cal(m.cv)).append(",\"calT\":").append(cal(m.ct))
                 .append(",\"hist\":").append(m.hist).append("}");
            }
            b.append("],\"alerts\":[");
            for (int i = 0; i < alerts.size(); i++) {
                Alert a = alerts.get(i);
                b.append(i > 0 ? "," : "").append("{\"id\":").append(a.id()).append(",\"machine\":").append(esc(a.machine()))
                 .append(",\"level\":").append(esc(a.level())).append(",\"msg\":").append(esc(a.msg()))
                 .append(",\"time\":").append(esc(a.time())).append(",\"ack\":").append(a.ack()[0]).append("}");
            }
            b.append("],\"calLog\":[");
            for (int i = calLog.size() - 1; i >= 0; i--) {
                CalEntry c = calLog.get(i);
                b.append(i < calLog.size() - 1 ? "," : "").append("{\"time\":").append(esc(c.time())).append(",\"machine\":").append(esc(c.machine()))
                 .append(",\"sensor\":").append(esc(c.sensor())).append(",\"method\":").append(esc(c.method()))
                 .append(",\"g\":").append(num(c.g())).append(",\"o\":").append(num(c.o())).append("}");
            }
            return b.append("]}").toString();
        }
    }

    static String csv() {
        synchronized (LOCK) {
            StringBuilder b = new StringBuilder("machine,line,vibration_mm_s,temp_c,health,status,calibrated\n");
            for (Machine m : machines)
                b.append(String.format(Locale.ROOT, "%s,%s,%.2f,%.1f,%d,%s,%s%n", m.name, m.line, m.v(), m.t(), m.health(), m.status(), m.cv.active() || m.ct.active()));
            return b.toString();
        }
    }

    // ---------- calibration ----------
    static String calibrate(Map<String, String> q) {
        try {
            int i = Integer.parseInt(q.get("machine"));
            Machine m = machines.get(i);
            boolean vib = "vib".equals(q.get("sensor"));
            double g, o;
            if ("one".equals(q.get("method"))) {
                g = 1; o = d(q, "ref1") - d(q, "raw1");                 // offset = reference - reading
            } else {
                double rl = d(q, "rawL"), rh = d(q, "rawH"), ql = d(q, "refL"), qh = d(q, "refH");
                if (rh == rl) return "{\"error\":\"High and low sensor readings must be different.\"}";
                g = (qh - ql) / (rh - rl); o = ql - rl * g;             // gain = d(ref)/d(raw)
            }
            synchronized (LOCK) {
                Cal c = vib ? m.cv : m.ct; c.g = g; c.o = o;
                calLog.add(new CalEntry(LocalTime.now().format(TF), m.name, vib ? "Vibration" : "Temperature", q.get("method"), g, o));
            }
            return "{\"ok\":true}";
        } catch (Exception e) { return "{\"error\":\"Fill in every field with valid numbers.\"}"; }
    }

    static double d(Map<String, String> q, String k) { return Double.parseDouble(q.get(k)); }

    static Map<String, String> params(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String p : raw.split("&")) { String[] kv = p.split("=", 2); if (kv.length == 2) m.put(kv[0], java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8)); }
        return m;
    }

    // ---------- server ----------
    static void send(HttpExchange ex, int code, String type, byte[] body, String... extra) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        for (int i = 0; i + 1 < extra.length; i += 2) ex.getResponseHeaders().set(extra[i], extra[i + 1]);
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    static void json(HttpExchange ex, String s) throws IOException { send(ex, 200, "application/json", s.getBytes(StandardCharsets.UTF_8)); }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.createContext("/", ex -> {
            Path p = Path.of("index.html");
            if (!ex.getRequestURI().getPath().equals("/") || !Files.exists(p)) { send(ex, 404, "text/plain", "index.html not found next to Main.java".getBytes()); return; }
            send(ex, 200, "text/html", Files.readAllBytes(p));
        });
        server.createContext("/api/state", ex -> json(ex, stateJson()));
        server.createContext("/api/demo", ex -> { setDemo("true".equals(params(ex.getRequestURI().getQuery()).get("on"))); json(ex, "{\"ok\":true}"); });
        server.createContext("/api/calibrate", ex -> json(ex, calibrate(params(ex.getRequestURI().getQuery()))));
        server.createContext("/api/reset", ex -> {
            Map<String, String> q = params(ex.getRequestURI().getQuery());
            synchronized (LOCK) {
                Machine m = machines.get(Integer.parseInt(q.get("machine")));
                Cal c = "vib".equals(q.get("sensor")) ? m.cv : m.ct; c.g = 1; c.o = 0;
            }
            json(ex, "{\"ok\":true}");
        });
        server.createContext("/api/ack", ex -> {
            String id = params(ex.getRequestURI().getQuery()).get("id");
            synchronized (LOCK) { for (Alert a : alerts) if (id == null || id.equals("all") || id.equals(String.valueOf(a.id()))) a.ack()[0] = true; }
            json(ex, "{\"ok\":true}");
        });
        server.createContext("/api/report.csv", ex -> send(ex, 200, "text/csv", csv().getBytes(StandardCharsets.UTF_8),
            "Content-Disposition", "attachment; filename=machine-report.csv"));

        Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; })
            .scheduleAtFixedRate(Main::tick, 2, 2, TimeUnit.SECONDS);
        server.start();
        System.out.println("Machine Monitor running -> http://localhost:8080  (Ctrl+C to stop)");
    }
}
