package novatransit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;

public class PollerMain {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId EASTERN = ZoneId.of("America/New_York");
    private static final DateTimeFormatter SEPTA_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    //note: schedule times look like "12/06/26 09:23 pm" (lowercase am/pm, case-insensitive)
    private static final DateTimeFormatter SCHEDULE_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("MM/dd/yy hh:mm a")
            .toFormatter(Locale.US);

    record Departure(String stopLabel, String direction, String tripId, String destination,
                     Instant scheduledTime, Integer delayMinutes, boolean live) {}

    interface Fetcher {
        List<Departure> fetch() throws Exception;
    } //end fetcher

    public static void main(String[] args) throws Exception {
        String dbUrl = "jdbc:postgresql://" + System.getenv("DB_HOST") + ":"
                + System.getenv("DB_PORT") + "/" + System.getenv("DB_NAME");

        while (true) {
            try (Connection db = DriverManager.getConnection(
                    dbUrl, System.getenv("DB_USER"), System.getenv("DB_PASSWORD"))) {
                poll(db, "rail", PollerMain::fetchRail);
                poll(db, "nhsl", PollerMain::fetchNhsl);
                poll(db, "bus", PollerMain::fetchBus);
            } catch (Exception e) {
                System.out.println("Poll cycle failed: " + e.getMessage());
            } //end try/catch block
            Thread.sleep(30_000);
        } //end while
    } //end main

    //runs one source; fetches, then saves (if fetch fails, old rows are left alone)
    private static void poll(Connection db, String source, Fetcher fetcher) throws SQLException {
        List<Departure> rows;
        try {
            rows = fetcher.fetch();
        } catch (Exception e) {
            recordFailure(db, source, e.getMessage());
            System.out.println(source + ": fetch failed, keeping old data: " + e.getMessage());
            return;
        } //end try/catch block
        saveSnapshot(db, source, rows);
        System.out.println(source + ": saved " + rows.size() + " departures");
    } //end poll

    private static String httpGet(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("HTTP " + response.statusCode());
        } //end if
        return response.body();
    } //end httpGet

    private static List<Departure> fetchRail() throws Exception {
        String body = httpGet("https://www3.septa.org/api/Arrivals/index.php?station=Villanova&results=5");
        List<Departure> rows = new ArrayList<>();
        JsonNode root = JSON.readTree(body);
        // The top-level key is a changing sentence, so grab its value instead of looking it up by name.
        // After the last train of the night the board can come back empty, which is not an error.
        if (root.elements().hasNext()) {
            JsonNode directions = root.elements().next();
            for (JsonNode directionObj : directions) {
                Iterator<Map.Entry<String, JsonNode>> fields = directionObj.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    for (JsonNode train : entry.getValue()) {
                        Instant scheduled = LocalDateTime
                                .parse(train.get("sched_time").asText(), SEPTA_TIME)
                                .atZone(EASTERN)
                                .toInstant();
                        rows.add(new Departure(
                                "Villanova Station",
                                entry.getKey(),
                                train.get("train_id").asText(),
                                train.get("destination").asText(),
                                scheduled,
                                parseDelay(train.get("status").asText()),
                                true));
                    } //end inner for
                } //end while
            } //end outer for
        } //end if

        //for any direction w no live trains, fills in from timetable so that smth always shows
        boolean hasNorth = rows.stream().anyMatch(d -> d.direction().equals("Northbound"));
        boolean hasSouth = rows.stream().anyMatch(d -> d.direction().equals("Southbound"));
        if (!hasNorth || !hasSouth) {
            try {
                for (Departure s : fetchRailSchedule()) {
                    boolean northbound = s.direction().equals("Northbound");
                    if (northbound ? !hasNorth : !hasSouth) rows.add(s);
                } //end for
            } catch (Exception e) {
                System.out.println("rail: timetable fallback failed: " + e.getMessage());
            } //end try/catch block
        } //end if
        return rows;
    } //end fetchRail

    //Regional Rail timetable for Villanova station (stop 90514); direction 0 heads toward
    //Philadelphia (which SEPTA calls Northbound); direction 1 heads out toward Malvern
    private static List<Departure> fetchRailSchedule() throws Exception {
        String body = httpGet("https://www3.septa.org/api/BusSchedules/index.php?stop_id=90514");
        List<Departure> rows = new ArrayList<>();
        JsonNode root = JSON.readTree(body);
        if (!root.isObject()) {
            return rows;
        } //end if
        for (JsonNode routeTrips : root) {
            for (JsonNode trip : routeTrips) {
                Instant scheduled = LocalDateTime
                        .parse(trip.get("DateCalender").asText(), SCHEDULE_TIME)
                        .atZone(EASTERN)
                        .toInstant();
                String direction = trip.get("Direction").asText().equals("0") ? "Northbound" : "Southbound";
                rows.add(new Departure("Villanova Station", direction, trip.get("trip_id").asText(),
                        trip.get("DirectionDesc").asText(), scheduled, null, false));
            } //end inner for
        } //end outer for
        return rows;
    } //end fetchRailSchedule

    //Norristown High Speed Line (also called line M now): one stop ID per direction, timetable only (no live data exists)
    private static List<Departure> fetchNhsl() throws Exception {
        String label = "Villanova (Norristown High Speed Line)";
        List<Departure> rows = new ArrayList<>();
        rows.addAll(fetchSchedule("1929", label));
        rows.addAll(fetchSchedule("32193", label));
        return rows;
    }

    //Bus Route 105: timetable from BusSchedules, plus live delays from TransitView when trip IDs match (timetable acts as fallback)
    private static List<Departure> fetchBus() throws Exception {
        String label = "Lancaster Av & Villanova University";
        List<Departure> scheduled = new ArrayList<>();
        scheduled.addAll(fetchSchedule("19343", label));
        scheduled.addAll(fetchSchedule("19425", label));

        //live delay per trip ID (note: if this feed fails, timetable is fallback)
        //early buses count as on time (0); never tells a rider that a bus comes sooner than scheduled
        Map<String, Integer> lateByTrip = new HashMap<>();
        try {
            JsonNode root = JSON.readTree(httpGet("https://www3.septa.org/api/TransitView/index.php?route=105"));
            // With no buses on the road, SEPTA can return an empty list instead of an object.
            JsonNode buses = root.isObject() ? root.get("bus") : null;
            if (buses != null) {
                for (JsonNode bus : buses) {
                    lateByTrip.put(bus.get("trip").asText(), Math.max(0, bus.get("late").asInt()));
                } //end for
            } //end if
        } catch (Exception e) {
            System.out.println("bus: live feed failed, using timetable only: " + e.getMessage());
        } //end try/catch block

        List<Departure> rows = new ArrayList<>();
        int matched = 0;
        for (Departure d : scheduled) {
            Integer late = lateByTrip.get(d.tripId());
            if (late != null) {
                rows.add(new Departure(d.stopLabel(), d.direction(), d.tripId(),
                        d.destination(), d.scheduledTime(), late, true));
                matched++;
            } else {
                rows.add(d);
            } //end if/else block
        } //enf for
        System.out.println("bus: " + lateByTrip.size() + " live buses, " + matched + " matched to timetable");
        return rows;
    } //end fetchBus

    private static List<Departure> fetchSchedule(String stopId, String stopLabel) throws Exception {
        String body = httpGet("https://www3.septa.org/api/BusSchedules/index.php?stop_id=" + stopId);
        List<Departure> rows = new ArrayList<>();
        JsonNode root = JSON.readTree(body);
        if (!root.isObject()) {
            return rows;
        } //end if
        // top level is keyed by route name (eg, "M1", "105")
        for (JsonNode routeTrips : root) {
            for (JsonNode trip : routeTrips) {
                Instant scheduled = LocalDateTime
                        .parse(trip.get("DateCalender").asText(), SCHEDULE_TIME)
                        .atZone(EASTERN)
                        .toInstant();
                String destination = trip.get("DirectionDesc").asText();
                rows.add(new Departure(stopLabel, destination, trip.get("trip_id").asText(),
                        destination, scheduled, null, false));
            } //end inner for
        } //end outer for
        return rows;
    } //end fetchSchedule

    //notes: "On Time" = 0, "3 min" = 3, anything else (eg, "Cancelled") = null
    private static Integer parseDelay(String status) {
        if (status == null) return null;
        if (status.equalsIgnoreCase("On Time")) return 0;
        String digits = status.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? null : Integer.valueOf(digits);
    } //end parseDelay

    private static void saveSnapshot(Connection db, String source, List<Departure> rows)
            throws SQLException {
        db.setAutoCommit(false);
        try {
            try (PreparedStatement del = db.prepareStatement(
                    "DELETE FROM departures WHERE source = ?")) {
                del.setString(1, source);
                del.executeUpdate();
            } //end inner try
            try (PreparedStatement ins = db.prepareStatement(
                    "INSERT INTO departures (source, stop_label, direction, trip_id, destination, "
                            + "scheduled_time, delay_minutes, is_live) VALUES (?,?,?,?,?,?,?,?)")) {
                for (Departure d : rows) {
                    ins.setString(1, source);
                    ins.setString(2, d.stopLabel());
                    ins.setString(3, d.direction());
                    ins.setString(4, d.tripId());
                    ins.setString(5, d.destination());
                    ins.setTimestamp(6, Timestamp.from(d.scheduledTime()));
                    if (d.delayMinutes() == null) {
                        ins.setNull(7, Types.INTEGER);
                    } else {
                        ins.setInt(7, d.delayMinutes());
                    } //end if/else block
                    ins.setBoolean(8, d.live());
                    ins.addBatch();
                } //end for
                ins.executeBatch();
            } //end inner try
            try (PreparedStatement st = db.prepareStatement(
                    "UPDATE source_status SET last_success_at = now(), last_attempt_at = now(), "
                            + "last_error = NULL WHERE source = ?")) {
                st.setString(1, source);
                st.executeUpdate();
            } //end inner try
            db.commit();
        } catch (SQLException e) {
            db.rollback();
            throw e;
        } //end try/catch block
    } //end saveSnapshot

    private static void recordFailure(Connection db, String source, String message)
            throws SQLException {
        try (PreparedStatement st = db.prepareStatement(
                "UPDATE source_status SET last_attempt_at = now(), last_error = ? WHERE source = ?")) {
            st.setString(1, message);
            st.setString(2, source);
            st.executeUpdate();
        } //end try
    }  //recordFailure
} //end class