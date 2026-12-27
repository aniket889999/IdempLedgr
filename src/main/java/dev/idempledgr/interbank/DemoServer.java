package dev.idempledgr.interbank;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Local web page for breaking payments by hand. Simulated banks, no real money. */
public final class DemoServer {
    private static final long TICK_MS = 50, DAY_MS = 86_400_000;

    private final Path dataRoot;
    private World world;
    private Audit lastAudit;
    private boolean unsafe;
    private int nextKey, resets;

    private DemoServer() throws IOException {
        dataRoot = Files.createTempDirectory("idempledgr-demo");
        reset();
    }

    private void reset() {
        Path dir = dataRoot.resolve("run" + ++resets);
        var config = new PaymentSwitch.Config(2_500, 5 * 60_000, RetryPolicy.exponential(4_000, 300_000, 1), FinalityListener.NONE);
        world = new World(1, System.currentTimeMillis(), true, name -> Journal.file(dir.resolve(name + ".journal")), config);
        world.network.delays(500, 700);
        world.alpha.openAccount("asha", 10_000_00);
        world.beta.openAccount("ravi", 2_000_00);
        world.beta.openAccount("chai-shop", 500_00);
        world.sw.setUnsafeRefunds(unsafe);
        nextKey = 0;
    }

    private synchronized void tick() {
        try {
            world.sim.runFor(TICK_MS);
        } catch (RuntimeException e) {
            e.printStackTrace();
        }
    }

    private synchronized void act(Map<String, String> q) {
        String action = q.getOrDefault("action", "");
        switch (action) {
            case "pay" -> pay(q.getOrDefault("scenario", "normal"), Long.parseLong(q.getOrDefault("rupees", "500")),
                    PaymentKind.valueOf(q.getOrDefault("kind", "TRANSFER")));
            case "crash" -> { Node n = node(q.get("node")); world.log.add("", "crash", n.name() + " crashed, memory lost"); n.crash(); }
            case "restart" -> node(q.get("node")).restart();
            case "cut", "reconnect" -> {
                Node n = node(q.get("node"));
                world.network.setOffline(n.name(), action.equals("cut"));
                world.log.add("", action.equals("cut") ? "crash" : "restart", n.name() + (action.equals("cut") ? " is cut off from the network" : " is back on the network"));
            }
            case "day" -> { world.sim.runFor(DAY_MS); world.log.add("", "clock", "One day passed"); }
            case "unsafe" -> { unsafe = q.get("on").equals("true"); world.sw.setUnsafeRefunds(unsafe); }
            case "reset" -> reset();
            default -> throw new IllegalArgumentException("unknown action");
        }
    }

    private void pay(String scenario, long rupees, PaymentKind kind) {
        if (rupees < 1 || rupees > 100_000) throw new IllegalArgumentException("Enter an amount from 1 to 100000");
        world.network.clearArmed();
        world.beta.disarmCrash();
        switch (scenario) {
            case "normal" -> {}
            case "reply-lost" -> world.network.failNext(Msg.Type.CREDITED, Network.Fault.DROP, 0);
            case "twice" -> world.network.failNext(Msg.Type.CREDIT, Network.Fault.DUPLICATE, 0);
            case "late" -> world.network.failNext(Msg.Type.CREDIT, Network.Fault.DELAY, 9_000);
            case "crash" -> {
                if (!world.beta.isUp()) throw new IllegalStateException("BetaBank is already down");
                world.beta.crashAfterNextCommit();
                Bank beta = world.beta;
                world.sim.after(10_000, beta::restart);
            }
            default -> throw new IllegalArgumentException("unknown scenario");
        }
        String key = "tap-" + ++nextKey, payee = kind == PaymentKind.MERCHANT ? "chai-shop" : "ravi";
        world.sw.submit(key, "AlphaBank", "asha", "BetaBank", payee, rupees * 100, kind);
        if (scenario.equals("twice")) world.sw.submit(key, "AlphaBank", "asha", "BetaBank", payee, rupees * 100, kind);
    }

    private Node node(String name) {
        return world.nodes().stream().filter(n -> n.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown node"));
    }

    private synchronized String state() {
        long now = world.sim.now();
        boolean allUp = world.nodes().stream().allMatch(Node::isUp);
        if (allUp) lastAudit = world.audit();
        Audit a = lastAudit;
        String nodes = world.nodes().stream().map(n -> "{\"name\":" + str(n.name()) + ",\"up\":" + n.isUp()
                + ",\"offline\":" + world.network.isOffline(n.name()) + ",\"accounts\":{"
                + (n instanceof Bank b ? b.balances().entrySet().stream().filter(e -> e.getKey().charAt(0) != '~')
                        .map(e -> str(e.getKey()) + ":" + e.getValue()).collect(Collectors.joining(",")) : "")
                + "}}").collect(Collectors.joining(","));
        String payments = world.sw.payments().stream().map(p -> "{\"id\":" + str(p.id) + ",\"amount\":" + p.amount
                + ",\"kind\":\"" + p.kind + "\",\"payee\":" + str(p.payeeAccount) + ",\"state\":\"" + p.state()
                + "\",\"final\":" + p.state().isFinal() + ",\"compensation\":" + p.compensation()
                + ",\"lateFrom\":" + RefundDeadline.lateFromMs(p.createdAtMs, p.kind)
                + ",\"owedNow\":" + RefundDeadline.compensation(p.createdAtMs, now, p.kind)
                + ",\"lastDay\":" + str(RefundDeadline.lastDay(p.createdAtMs, p.kind).toString()) + "}")
                .collect(Collectors.joining(","));
        String events = world.log.all().stream().map(e -> "{\"id\":" + e.id() + ",\"at\":" + e.atMs() + ",\"p\":" + str(e.paymentId())
                + ",\"tag\":" + str(e.tag()) + ",\"text\":" + str(e.text()) + "}").collect(Collectors.joining(","));
        return "{\"run\":" + resets + ",\"now\":" + now + ",\"unsafe\":" + unsafe + ",\"live\":" + allUp
                + ",\"audit\":{\"customers\":" + a.customerMoney() + ",\"inTransit\":" + a.inTransit() + ",\"compensation\":" + a.compensationPaid()
                + ",\"opening\":" + a.opening() + ",\"created\":" + a.createdByError() + ",\"problems\":["
                + a.problems().stream().map(DemoServer::str).collect(Collectors.joining(",")) + "]}"
                + ",\"nodes\":[" + nodes + "],\"payments\":[" + payments + "],\"events\":[" + events + "]}";
    }

    private static String str(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void serve(HttpExchange x) throws IOException {
        try (x) {
            String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
            if (path.equals("/") && method.equals("GET")) {
                try (InputStream in = DemoServer.class.getResourceAsStream("/interbank/demo.html")) {
                    if (in == null) send(x, 500, "text/plain", "demo.html is missing from the classpath");
                    else send(x, 200, "text/html", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            } else if (path.equals("/api/state") && method.equals("GET")) {
                send(x, 200, "application/json", state());
            } else if (path.equals("/api/do") && method.equals("POST")) {
                Map<String, String> q = new HashMap<>();
                for (String kv : String.valueOf(x.getRequestURI().getQuery()).split("&")) {
                    String[] p = kv.split("=", 2);
                    if (p.length == 2) q.put(p[0], p[1]);
                }
                try {
                    act(q);
                    send(x, 200, "application/json", state());
                } catch (IllegalArgumentException | IllegalStateException e) {
                    send(x, 400, "text/plain", String.valueOf(e.getMessage()));
                }
            } else {
                send(x, 404, "text/plain", "not found");
            }
        }
    }

    private static void send(HttpExchange x, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8090;   // the main app uses 8080
        DemoServer demo = new DemoServer();
        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        http.createContext("/", demo::serve);
        http.setExecutor(Executors.newFixedThreadPool(4));
        http.start();
        Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate(demo::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
        System.out.println("Demo: http://localhost:" + port + "  (journals in " + demo.dataRoot + ", Ctrl+C to stop)");
    }
}
