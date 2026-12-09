package novatransit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.concurrent.Executors;

public class NovaTransitServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(8085), 0);
        //pool of threads so that several requests can be served at the same time.
        server.setExecutor(Executors.newFixedThreadPool(8));

        server.createContext("/health", exchange ->
                respond(exchange, 200, "text/plain", "Nova Transit is running"));
        server.createContext("/api/departures", NovaTransitServer::handleDepartures);
        server.createContext("/", NovaTransitServer::handleHome);

        server.start();
        System.out.println("Nova Transit listening on port 8085");
    } //end main

    private static Connection connect() throws Exception {
        String url = "jdbc:postgresql://" + System.getenv("DB_HOST") + ":"
                + System.getenv("DB_PORT") + "/" + System.getenv("DB_NAME");
        return DriverManager.getConnection(
                url, System.getenv("DB_USER"), System.getenv("DB_PASSWORD"));
    } //end connect

    private static void handleDepartures(HttpExchange exchange) throws IOException {
        try (Connection db = connect()) {
            ObjectNode result = JSON.createObjectNode();

            //how fresh each source is (stale means no successful fetch in the last 2 mins)
            ObjectNode sources = result.putObject("sources");
            try (Statement st = db.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT source, last_success_at, last_error, "
                                 + "EXTRACT(EPOCH FROM (now() - last_success_at)) AS age "
                                 + "FROM source_status")) {
                while (rs.next()) {
                    ObjectNode s = sources.putObject(rs.getString("source"));
                    Timestamp ts = rs.getTimestamp("last_success_at");
                    s.put("lastSuccessAt", ts == null ? null : ts.toInstant().toString());
                    s.put("lastError", rs.getString("last_error"));
                    s.put("stale", ts == null || rs.getDouble("age") > 120);
                } //end while
            } //end inner try

            //the departures (not including anything that left > 5 mins ago)
            ArrayNode departures = result.putArray("departures");
            try (Statement st = db.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT source, stop_label, direction, trip_id, destination, "
                                 + "scheduled_time, delay_minutes, is_live "
                                 + "FROM departures "
                                 + "WHERE scheduled_time >= now() - interval '5 minutes' "
                                 + "ORDER BY scheduled_time")) {
                while (rs.next()) {
                    ObjectNode d = departures.addObject();
                    d.put("source", rs.getString("source"));
                    d.put("stop", rs.getString("stop_label"));
                    d.put("direction", rs.getString("direction"));
                    d.put("tripId", rs.getString("trip_id"));
                    d.put("destination", rs.getString("destination"));
                    d.put("scheduledTime", rs.getTimestamp("scheduled_time").toInstant().toString());
                    int delay = rs.getInt("delay_minutes");
                    if (rs.wasNull()) {
                        d.putNull("delayMinutes");
                    } else {
                        d.put("delayMinutes", delay);
                    } //end if/else block
                    d.put("live", rs.getBoolean("is_live"));
                } //end while
            } //end inner try

            respond(exchange, 200, "application/json",
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        } catch (Exception e) {
            respond(exchange, 500, "text/plain", "Database error: " + e.getMessage());
        } //end try/catch block
    }

    private static void handleHome(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestURI().getPath().equals("/")) {
            respond(exchange, 404, "text/plain", "Not found");
            return;
        } //end if
        try (InputStream in = NovaTransitServer.class.getResourceAsStream("/index.html")) {
            if (in == null) {
                respond(exchange, 500, "text/plain", "index.html missing");
                return;
            } //end if
            respond(exchange, 200, "text/html", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } //end try
    } //end handleHome

    private static void respond(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        } //end try
    } //end respond
}