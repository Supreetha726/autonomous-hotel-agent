import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HotelAgent {

    private static final String BASE_URL = "https://ai-interview.azzurrohotels.com/api/hotel/v1";
    private static final String API_KEY = System.getenv("HOTEL_API_KEY");

    private static final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private long lastReqTime = 0;
    private int afterCursor = 0;
    private String lastSyncedHour = "";

    private final Map<Integer, Room> rooms = new TreeMap<>();
    private final Map<String, Booking> bookings = new LinkedHashMap<>();
    private final Queue<Integer> cleanQueue = new LinkedList<>();
    private final Queue<Integer> repairQueue = new LinkedList<>();
    private final Set<String> repliedMessages = new HashSet<>();
    private final Set<String> processedEventKeys = new HashSet<>();
    private final Set<Integer> blockedRooms = new HashSet<>();

    private int activeCleaners = 0;
    private int activeRepairs = 0;

    static class Room {
        int room;
        int floor;
        String type;
        String occupiedBy;
        boolean clean;
        boolean cleanerInside;
    }

    static class Booking {
        String bookingId;
        String guest;
        String roomType;
        int children;
        boolean stepFree;
        int nights;
        String status;
        Integer room;
        String comment;
    }

    public static void main(String[] args) throws Exception {
        if (API_KEY == null || API_KEY.isBlank()) {
            System.err.println("ERROR: Set HOTEL_API_KEY environment variable first!");
            System.exit(1);
        }
        HotelAgent agent = new HotelAgent();
        if (args.length > 0) {
            agent.runManualCommand(args);
            return;
        }
        agent.run();
    }

    private void runManualCommand(String[] args) throws Exception {
        switch (args[0].toLowerCase()) {
            case "move" -> {
                String bId = args[1];
                int room = Integer.parseInt(args[2]);
                System.out.println("Manual assign: " + bId + " -> " + room);
                System.out.println(post("/assign", String.format("{\"booking_id\":\"%s\",\"room\":%d}", bId, room)));
            }
            case "clean" -> {
                int room = Integer.parseInt(args[1]);
                System.out.println("Manual clean: " + room);
                System.out.println(post("/clean", String.format("{\"room\":%d}", room)));
            }
            case "status" -> {
                System.out.println("ROOMS: " + get("/rooms"));
                System.out.println("BOOKINGS: " + get("/bookings"));
            }
            default -> System.out.println("Commands: move <booking_id> <room> | clean <room> | status");
        }
    }

    // --- Resilient HTTP Helpers with Automatic Retry on 503/504 ---

    private synchronized void throttle() {
        long now = System.currentTimeMillis();
        long wait = 260 - (now - lastReqTime);
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException ignored) {}
        }
        lastReqTime = System.currentTimeMillis();
    }

    private String get(String path) throws Exception {
        for (int attempt = 1; attempt <= 6; attempt++) {
            throttle();
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(BASE_URL + path))
                        .header("Authorization", "Bearer " + API_KEY)
                        .header("Accept", "application/json")
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
                HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    return res.body();
                }
                System.err.printf("[GET %d] %s (retry %d/6)%n", res.statusCode(), path, attempt);
            } catch (Exception e) {
                System.err.printf("[GET Timeout/Err] %s: %s (retry %d/6)%n", path, e.getMessage(), attempt);
            }
            Thread.sleep(500L * attempt);
        }
        throw new RuntimeException("GET failed after 6 attempts: " + path);
    }

    private String post(String path, String jsonBody) throws Exception {
        for (int attempt = 1; attempt <= 6; attempt++) {
            throttle();
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(BASE_URL + path))
                        .header("Authorization", "Bearer " + API_KEY)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                        .build();
                HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    return res.body();
                }
                if (res.statusCode() >= 400 && res.statusCode() < 500) {
                    System.err.printf("[POST %d] %s %s -> %s%n", res.statusCode(), path, jsonBody, res.body());
                    return res.body();
                }
                System.err.printf("[POST %d] %s (retry %d/6)%n", res.statusCode(), path, attempt);
            } catch (Exception e) {
                System.err.printf("[POST Timeout/Err] %s: %s (retry %d/6)%n", path, e.getMessage(), attempt);
            }
            Thread.sleep(500L * attempt);
        }
        System.err.println("[POST FAILED] Gave up on: " + path + " " + jsonBody);
        return "{}";
    }

    // --- JSON Parsers ---

    private String extractString(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(json);
        return m.find() ? unescape(m.group(1)) : null;
    }

    private Integer extractInt(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private Boolean extractBool(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)");
        Matcher m = p.matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : null;
    }

    private List<String> splitJsonObjects(String arraySection) {
        List<String> objs = new ArrayList<>();
        if (arraySection == null) return objs;
        int depth = 0, start = -1;
        boolean inStr = false;
        for (int i = 0; i < arraySection.length(); i++) {
            char c = arraySection.charAt(i);
            if (c == '"' && (i == 0 || arraySection.charAt(i - 1) != '\\')) inStr = !inStr;
            if (!inStr) {
                if (c == '{') {
                    if (depth == 0) start = i;
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0 && start != -1) {
                        objs.add(arraySection.substring(start, i + 1));
                        start = -1;
                    }
                }
            }
        }
        return objs;
    }

    private String extractArrayRaw(String json, String key) {
        int idx = json.indexOf("\"" + key + "\"");
        if (idx == -1) return null;
        int bracketStart = json.indexOf('[', idx);
        if (bracketStart == -1) return null;
        int depth = 0;
        boolean inStr = false;
        for (int i = bracketStart; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && (i == 0 || json.charAt(i - 1) != '\\')) inStr = !inStr;
            if (!inStr) {
                if (c == '[') depth++;
                else if (c == ']') {
                    depth--;
                    if (depth == 0) return json.substring(bracketStart, i + 1);
                }
            }
        }
        return null;
    }

    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "");
    }

    private String unescape(String s) {
        return s.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n");
    }

    // --- Sync State ---

    private void syncRoomsAndBookings() throws Exception {
        String roomsJson = get("/rooms");
        String roomsArr = extractArrayRaw(roomsJson, "rooms");
        if (roomsArr == null && roomsJson.trim().startsWith("[")) roomsArr = roomsJson;

        for (String obj : splitJsonObjects(roomsArr)) {
            Integer rNum = extractInt(obj, "room");
            if (rNum == null) continue;
            Room r = rooms.computeIfAbsent(rNum, k -> new Room());
            r.room = rNum;
            Integer fl = extractInt(obj, "floor");
            r.floor = (fl != null) ? fl : (rNum / 100);
            String tp = extractString(obj, "type");
            r.type = (tp != null) ? tp : inferType(rNum);
            r.occupiedBy = extractString(obj, "occupied_by");
            Boolean cl = extractBool(obj, "clean");
            r.clean = (cl != null) ? cl : true;
            Boolean ci = extractBool(obj, "cleaner_inside");
            r.cleanerInside = (ci != null) ? ci : false;

            if (!r.clean && r.occupiedBy == null && !r.cleanerInside && !cleanQueue.contains(rNum)) {
                cleanQueue.add(rNum);
            }
        }

        String bookingsJson = get("/bookings");
        String bookingsArr = extractArrayRaw(bookingsJson, "bookings");
        if (bookingsArr == null && bookingsJson.trim().startsWith("[")) bookingsArr = bookingsJson;

        for (String obj : splitJsonObjects(bookingsArr)) {
            String bId = extractString(obj, "booking_id");
            if (bId == null) continue;
            Booking b = bookings.computeIfAbsent(bId, k -> new Booking());
            b.bookingId = bId;
            if (extractString(obj, "guest") != null) b.guest = extractString(obj, "guest");
            if (extractString(obj, "room_type") != null) b.roomType = extractString(obj, "room_type");
            if (extractInt(obj, "children") != null) b.children = extractInt(obj, "children");
            if (extractBool(obj, "step_free") != null) b.stepFree = extractBool(obj, "step_free");
            if (extractInt(obj, "nights") != null) b.nights = extractInt(obj, "nights");
            if (extractString(obj, "status") != null) b.status = extractString(obj, "status");
            if (extractInt(obj, "room") != null) b.room = extractInt(obj, "room");
            if (extractString(obj, "comment") != null) b.comment = extractString(obj, "comment");
        }
        System.out.printf("[SYNC] Loaded %d rooms and %d bookings.%n", rooms.size(), bookings.size());
    }

    private String inferType(int rNum) {
        int d = rNum % 10;
        if (d == 1 || d == 2) return "single";
        if (d == 3 || d == 4) return "double";
        return "family";
    }

    private int typeRank(String type) {
        if (type == null) return 1;
        return switch (type.toLowerCase()) {
            case "double" -> 2;
            case "family" -> 3;
            default -> 1;
        };
    }

    // --- Smart Room Selection ---

    private Integer findBestRoom(Booking b) {
        int reqRank = typeRank(b.roomType);
        String c = (b.comment != null) ? b.comment.toLowerCase() : "";

        boolean mustFloor1 = b.stepFree || c.contains("ground") || c.contains("floor 1")
                || c.contains("first floor") || c.contains("no stairs") || c.contains("wheelchair") || c.contains("step");
        boolean maxFloor2 = c.contains("nothing above the second") || c.contains("scared of heights")
                || c.contains("not too high") || c.contains("low floor") || c.contains("lower floor")
                || c.contains("afraid of heights");
        boolean highFloor = c.contains("high floor") || c.contains("top floor") || c.contains("upper") || c.contains("view");
        boolean quiet = c.contains("quiet") || c.contains("noise") || c.contains("light sleeper") || c.contains("away from");

        Set<Integer> reserved = new HashSet<>();
        for (Booking other : bookings.values()) {
            if (!other.bookingId.equals(b.bookingId) && other.room != null
                    && !"cancelled".equalsIgnoreCase(other.status) && !"checked_out".equalsIgnoreCase(other.status)) {
                reserved.add(other.room);
            }
        }

        int bestRoom = -1;
        int bestScore = Integer.MIN_VALUE;

        for (Room r : rooms.values()) {
            if (blockedRooms.contains(r.room)) continue;
            if (r.occupiedBy != null || reserved.contains(r.room) || !r.clean || r.cleanerInside) continue;
            if (typeRank(r.type) < reqRank) continue;
            if (mustFloor1 && r.floor != 1) continue;
            if (maxFloor2 && r.floor > 2) continue;

            int score = 0;
            if (b.roomType != null && r.type.equalsIgnoreCase(b.roomType)) score += 25;
            if (highFloor && r.floor >= 3) score += 15;
            if (maxFloor2 && r.floor <= 2) score += 15;
            if (quiet && (r.room % 10 == 1 || r.room % 10 == 5)) score += 10;

            if (score > bestScore) {
                bestScore = score;
                bestRoom = r.room;
            }
        }
        return bestRoom == -1 ? null : bestRoom;
    }

    private void assignRoom(String bookingId, String reason) throws Exception {
        Booking b = bookings.get(bookingId);
        if (b == null || "cancelled".equalsIgnoreCase(b.status) || "checked_out".equalsIgnoreCase(b.status)) return;

        Integer chosen = findBestRoom(b);
        if (chosen != null) {
            System.out.printf("[ASSIGN] %s (%s, step_free=%b, comment='%s') -> Room %d [%s]%n",
                    bookingId, b.roomType, b.stepFree, b.comment == null ? "" : b.comment, chosen, reason);
            post("/assign", String.format("{\"booking_id\":\"%s\",\"room\":%d}", escapeJson(bookingId), chosen));
            b.room = chosen;
        } else {
            System.out.printf("[WARN] No clean suitable room right now for %s%n", bookingId);
        }
    }

    // --- Cleaners & Repair Queues ---

    private void processQueues() throws Exception {
        while (!cleanQueue.isEmpty() && activeCleaners < 2) {
            int rNum = cleanQueue.poll();
            Room r = rooms.get(rNum);
            if (r != null && !r.clean && r.occupiedBy == null && !r.cleanerInside) {
                System.out.printf("[CLEAN] Sending cleaner to Room %d%n", rNum);
                post("/clean", String.format("{\"room\":%d}", rNum));
                r.cleanerInside = true;
                activeCleaners++;
            }
        }

        while (!repairQueue.isEmpty() && activeRepairs < 1) {
            int rNum = repairQueue.poll();
            System.out.printf("[REPAIR] Sending repair person to Room %d%n", rNum);
            post("/repair", String.format("{\"room\":%d}", rNum));
            activeRepairs++;
        }
    }

    // --- Multilingual & Word-Boundary Guest Message Classifier ---

    private void handleMessage(String mId, String bId, String text, String time) throws Exception {
        if (mId == null || repliedMessages.contains(mId)) return;
        Booking b = bookings.get(bId);
        Integer rNum = (b != null) ? b.room : null;
        System.out.printf("[%s] MSG %s (Booking %s, Room %s): %s%n", time, mId, bId, rNum, text);

        String t = text.toLowerCase();
        List<String> topics = new ArrayList<>();
        boolean escalate = false;
        boolean repair = false;

        if (matchesRegex(t, "\\b(refund|money back|compensat\\w*|overcharg\\w*|reimburs\\w*|reembolso)\\b")) {
            topics.add("refund");
            escalate = true;
        }
        if (matchesRegex(t, "\\b(hurt|injur\\w*|unsafe|spark\\w*|fire|blood|glass|slip\\w*|emergency|danger\\w*|smoke|burning|burn|peligro|fuego|herid\\w*)\\b")) {
            topics.add("safety");
            escalate = true;
        }
        if (matchesRegex(t, "\\b(broken|not working|doesn't work|stopped working|leak\\w*|no hot water|cold water|heater|heating|ac|air con\\w*|tv|television|light\\w*|clogged|lock\\w*|flush|window|shower|tap|radiator|ducha|no funciona|agua|roto|aire|calefacci\\w*|panne|cass\\w*|kaputt)\\b")) {
            topics.add("room_problem");
            repair = true;
        }
        if (matchesRegex(t, "\\b(noise|noisy|loud|party|music|barking|shouting|ruido|bruit|l\\u00e4rm)\\b")) {
            topics.add("noise");
        }
        if (matchesRegex(t, "\\b(late|delayed|after midnight|arrive at|11pm|10pm|midnight|tarde|retard)\\b")) {
            topics.add("late_arrival");
        }
        if (matchesRegex(t, "\\b(early|before check|check in early|couple of hours before|temprano)\\b")) {
            topics.add("early_checkin");
        }
        if (matchesRegex(t, "\\b(lost|left my|left a|left behind|forgot|missing|handed it in|wallet|jacket|charger|passport|bag|perdido|olvid\\w*)\\b")) {
            topics.add("lost_property");
        }
        if (t.contains("?") && !topics.contains("question")) {
            if (topics.isEmpty() || matchesRegex(t, "\\b(what time|how much|is there|where|can we|could we|do you|has anyone|breakfast|parking|wifi)\\b")) {
                topics.add("question");
            }
        }
        if (topics.isEmpty()) {
            topics.add("question");
        }

        StringBuilder reply = new StringBuilder("Thank you for contacting us. ");
        if (escalate) {
            reply.append("I have escalated your message directly to our duty manager, who will review this with you right away. ");
        }
        if (repair) {
            reply.append("I have dispatched our maintenance technician to your room to fix the issue as quickly as possible. ");
        }
        if (!escalate && !repair) {
            reply.append("We have noted your message and our team is happy to assist you.");
        }

        StringBuilder topicsJson = new StringBuilder("[");
        for (int i = 0; i < topics.size(); i++) {
            if (i > 0) topicsJson.append(",");
            topicsJson.append("\"").append(topics.get(i)).append("\"");
        }
        topicsJson.append("]");

        String body = String.format(
                "{\"message_id\":\"%s\",\"text\":\"%s\",\"topics\":%s,\"escalate\":%b}",
                escapeJson(mId), escapeJson(reply.toString().trim()), topicsJson, escalate
        );
        post("/reply", body);
        repliedMessages.add(mId);
        System.out.printf("   -> Replied (escalate=%b, topics=%s)%n", escalate, topics);

        if (repair && rNum != null && !repairQueue.contains(rNum)) {
            repairQueue.add(rNum);
        }
    }

    private boolean matchesRegex(String text, String regex) {
        return Pattern.compile(regex).matcher(text).find();
    }

    // --- Automatic Notice Handler ---

    private void handleNotice(String text, String occurredAt) throws Exception {
        System.out.println("\n============================================================");
        System.out.println("🚨 URGENT MID-DAY NOTICE AT " + occurredAt + " 🚨");
        System.out.println(text);
        System.out.println("============================================================\n");

        syncRoomsAndBookings();

        String lower = text.toLowerCase();
        Set<Integer> affectedRooms = new LinkedHashSet<>();

        Matcher rmMatcher = Pattern.compile("\\b([1-4]0[1-5])\\b").matcher(text);
        while (rmMatcher.find()) {
            affectedRooms.add(Integer.parseInt(rmMatcher.group(1)));
        }

        if (lower.contains("floor 1") || lower.contains("first floor")) affectedRooms.addAll(List.of(101,102,103,104,105));
        if (lower.contains("floor 2") || lower.contains("second floor")) affectedRooms.addAll(List.of(201,202,203,204,205));
        if (lower.contains("floor 3") || lower.contains("third floor")) affectedRooms.addAll(List.of(301,302,303,304,305));
        if (lower.contains("floor 4") || lower.contains("fourth floor")) affectedRooms.addAll(List.of(401,402,403,404,405));

        if (!affectedRooms.isEmpty() && (lower.contains("move") || lower.contains("empty") || lower.contains("evacuat") || lower.contains("vacate") || lower.contains("out of"))) {
            blockedRooms.addAll(affectedRooms);
            System.out.println("[NOTICE ACTION] Blocking & clearing rooms: " + affectedRooms);

            for (int rNum : affectedRooms) {
                for (Booking b : bookings.values()) {
                    if (b.room != null && b.room == rNum
                            && !"cancelled".equalsIgnoreCase(b.status) && !"checked_out".equalsIgnoreCase(b.status)) {
                        System.out.println("[NOTICE ACTION] Moving booking " + b.bookingId + " out of Room " + rNum);
                        b.room = null;
                        assignRoom(b.bookingId, "emergency notice relocation");
                    }
                }
                Room r = rooms.get(rNum);
                if (r != null) {
                    r.occupiedBy = null;
                    if (!r.clean && !r.cleanerInside && !cleanQueue.contains(rNum)) {
                        cleanQueue.add(rNum);
                    }
                }
            }
        }
    }

    // --- Event Handling ---

    private void handleEvent(String evJson) throws Exception {
        String type = extractString(evJson, "type");
        String occurredAt = extractString(evJson, "occurred_at");
        Integer evId = extractInt(evJson, "event_id");
        if (evId == null) evId = extractInt(evJson, "id");

        String dedupKey = (evId != null) ? ("ID:" + evId) : (type + "|" + occurredAt + "|" + evJson.hashCode());
        if (processedEventKeys.contains(dedupKey)) return;
        processedEventKeys.add(dedupKey);

        if (type == null) return;

        switch (type) {
            case "booking.created" -> {
                String bId = extractString(evJson, "booking_id");
                Booking b = bookings.computeIfAbsent(bId, k -> new Booking());
                b.bookingId = bId;
                b.guest = extractString(evJson, "guest");
                b.roomType = extractString(evJson, "room_type");
                Boolean sf = extractBool(evJson, "step_free");
                b.stepFree = sf != null && sf;
                b.comment = extractString(evJson, "comment");
                b.status = "confirmed";
                System.out.printf("[%s] New booking %s (%s, step_free=%b, comment='%s')%n",
                        occurredAt, bId, b.roomType, b.stepFree, b.comment);
                assignRoom(bId, "new booking");
            }
            case "booking.changed" -> {
                String bId = extractString(evJson, "booking_id");
                Booking b = bookings.computeIfAbsent(bId, k -> new Booking());
                b.bookingId = bId;
                if (extractString(evJson, "room_type") != null) b.roomType = extractString(evJson, "room_type");
                if (extractBool(evJson, "step_free") != null) b.stepFree = extractBool(evJson, "step_free");
                if (extractString(evJson, "comment") != null) b.comment = extractString(evJson, "comment");
                System.out.printf("[%s] Booking changed: %s%n", occurredAt, bId);
                assignRoom(bId, "booking changed");
            }
            case "booking.cancelled" -> {
                String bId = extractString(evJson, "booking_id");
                System.out.printf("[%s] Booking cancelled: %s%n", occurredAt, bId);
                if (bookings.containsKey(bId)) {
                    bookings.get(bId).status = "cancelled";
                    bookings.get(bId).room = null;
                }
            }
            case "guest.arrived" -> {
                String bId = extractString(evJson, "booking_id");
                System.out.printf("[%s] Guest arrived: %s%n", occurredAt, bId);
                Booking b = bookings.get(bId);
                if (b == null || b.roomType == null) {
                    syncRoomsAndBookings();
                    b = bookings.get(bId);
                }
                // Fallback: if /bookings hasn't refreshed for this hour yet, create a placeholder so the guest NEVER leaves!
                if (b == null) {
                    b = new Booking();
                    b.bookingId = bId;
                    b.roomType = "double"; // Safe size for single or double
                    b.stepFree = false;
                    bookings.put(bId, b);
                }
                b.status = "arrived";
                boolean ok = b.room != null && !blockedRooms.contains(b.room)
                        && rooms.containsKey(b.room) && rooms.get(b.room).clean;
                if (!ok) {
                    assignRoom(bId, "urgent arrival");
                }
            }
            case "guest.checked_out" -> {
                String bId = extractString(evJson, "booking_id");
                Integer rNum = extractInt(evJson, "room");
                System.out.printf("[%s] Checked out: %s from Room %s%n", occurredAt, bId, rNum);
                if (bookings.containsKey(bId)) bookings.get(bId).status = "checked_out";
                if (rNum != null && rooms.containsKey(rNum)) {
                    rooms.get(rNum).occupiedBy = null;
                    rooms.get(rNum).clean = false;
                    if (!cleanQueue.contains(rNum)) cleanQueue.add(rNum);
                }
            }
            case "cleaning.finished" -> {
                Integer rNum = extractInt(evJson, "room");
                System.out.printf("[%s] Cleaning finished: Room %s%n", occurredAt, rNum);
                activeCleaners = Math.max(0, activeCleaners - 1);
                if (rNum != null && rooms.containsKey(rNum)) {
                    rooms.get(rNum).clean = true;
                    rooms.get(rNum).cleanerInside = false;
                }
                for (Booking b : bookings.values()) {
                    if ("arrived".equalsIgnoreCase(b.status) && b.room == null) {
                        assignRoom(b.bookingId, "post-cleaning");
                    }
                }
            }
            case "repair.finished" -> {
                Integer rNum = extractInt(evJson, "room");
                System.out.printf("[%s] Repair finished: Room %s%n", occurredAt, rNum);
                activeRepairs = Math.max(0, activeRepairs - 1);
            }
            case "message.received" -> {
                String mId = extractString(evJson, "message_id");
                String bId = extractString(evJson, "booking_id");
                String text = extractString(evJson, "text");
                if (!bookings.containsKey(bId)) syncRoomsAndBookings();
                handleMessage(mId, bId, text != null ? text : "", occurredAt);
            }
            case "notice" -> {
                String text = extractString(evJson, "text");
                handleNotice(text != null ? text : "", occurredAt);
            }
        }
    }

    public void run() {
        System.out.println("Connecting to Hotel API...");
        try {
            syncRoomsAndBookings();
            for (Booking b : bookings.values()) {
                if (b.room == null && ("confirmed".equalsIgnoreCase(b.status) || "arrived".equalsIgnoreCase(b.status))) {
                    assignRoom(b.bookingId, "initial sync");
                }
            }
        } catch (Exception e) {
            System.err.println("Initial sync error: " + e.getMessage());
        }

        while (true) {
            try {
                String statusJson = get("/status");
                String hotelTime = extractString(statusJson, "hotel_time");
                Boolean finished = extractBool(statusJson, "finished");
                Boolean dayFinished = extractBool(statusJson, "day_finished");
                if (Boolean.TRUE.equals(finished) || Boolean.TRUE.equals(dayFinished)) {
                    System.out.println("[" + hotelTime + "] Day finished! Exiting.");
                    break;
                }

                // Refresh /bookings at the start of every hotel hour to capture upcoming arrivals & comments!
                if (hotelTime != null && hotelTime.length() >= 2) {
                    String currentHour = hotelTime.substring(0, 2);
                    if (!currentHour.equals(lastSyncedHour)) {
                        lastSyncedHour = currentHour;
                        syncRoomsAndBookings();
                    }
                }

                String eventsJson = get("/events?after=" + afterCursor);
                String eventsArr = extractArrayRaw(eventsJson, "events");
                for (String ev : splitJsonObjects(eventsArr)) {
                    handleEvent(ev);
                    Integer evId = extractInt(ev, "event_id");
                    if (evId == null) evId = extractInt(ev, "id");
                    if (evId != null) afterCursor = Math.max(afterCursor, evId);
                }
                Integer nextVal = extractInt(eventsJson, "next");
                if (nextVal != null && nextVal > afterCursor) {
                    afterCursor = nextVal;
                }

                for (Booking b : bookings.values()) {
                    if (b.room == null && ("confirmed".equalsIgnoreCase(b.status) || "arrived".equalsIgnoreCase(b.status))) {
                        assignRoom(b.bookingId, "pending queue");
                    }
                }

                processQueues();
                Thread.sleep(2000);

            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                System.err.println("[Retry] " + e.getMessage());
                try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
            }
        }
    }
}
