package lt.vaidas.kelioneskydelis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import lt.vaidas.kelioneskydelis.OsmRoadPack.Block;
import lt.vaidas.kelioneskydelis.OsmRoadPack.NodeCoordinates;
import lt.vaidas.kelioneskydelis.OsmRoadPack.Proto;
import lt.vaidas.kelioneskydelis.OsmRoadPack.Way;

/** Builds the compact Lithuania enforcement database from a relation-preserving OSM PBF. */
public final class OsmEnforcementPack {
    record CameraNode(long id, Map<String, String> tags) {}
    record Member(long id, int type, String role) {}
    record Relation(long id, Map<String, String> tags, List<Member> members) {}
    record Point(int lat, int lon) {}
    private final Map<Long, CameraNode> cameras = new TreeMap<>();
    private final Map<Long, Relation> relations = new TreeMap<>();
    private final Map<Long, Way> ways = new HashMap<>();
    private final Map<Long, List<Way>> waysByNode = new HashMap<>();
    private NodeCoordinates coordinates;
    private long revision;

    public static void main(String[] args) throws IOException {
        if (args.length < 2 || args.length > 3) throw new IllegalArgumentException(
            "OsmEnforcementPack <lithuania.osm.pbf> <output> [--audit]");
        var generator = new OsmEnforcementPack();
        generator.read(Path.of(args[0]));
        generator.audit();
        if (args.length == 2) generator.write(Path.of(args[1]));
    }

    private void read(Path file) throws IOException {
        var roadWays = new ArrayList<Way>();
        var tags = new HashMap<Map<String, String>, Map<String, String>>();
        revision = OsmRoadPack.scanAllTags(file, block -> {
            readRestrictions(block);
            OsmRoadPack.readWays(block, roadWays, tags, true);
        });
        if (revision <= 0 || roadWays.isEmpty() || cameras.isEmpty() && relations.isEmpty()) {
            throw new IOException("No dated Lithuanian OSM roads or enforcement records");
        }
        var relevant = new java.util.TreeSet<Long>(cameras.keySet());
        relations.values().forEach(relation -> relation.members.forEach(member -> {
            if (member.type == 0) relevant.add(member.id);
        }));
        roadWays.forEach(way -> {
            ways.put(way.id(), way);
            for (long ref : way.refs()) {
                waysByNode.computeIfAbsent(ref, unused -> new ArrayList<>()).add(way);
            }
        });
        roadWays.add(new Way(0, relevant.stream().mapToLong(Long::longValue).toArray(), Map.of()));
        coordinates = new NodeCoordinates(roadWays);
        OsmRoadPack.readCoordinates(file, coordinates);
    }

    private void readRestrictions(Block block) throws IOException {
        for (Proto original : block.groups()) {
            var group = new Proto(original.data, original.position, original.end);
            for (int tag; (tag = group.tag()) != 0;) {
                switch (tag) {
                    case 10 -> readCameraNode(group.message(), block.strings());
                    case 18 -> readDenseTags(group.message(), block.strings());
                    case 34 -> readRelation(group.message(), block.strings());
                    default -> group.skip(tag);
                }
            }
        }
    }

    private void readCameraNode(Proto source, List<String> table) throws IOException {
        long id = 0;
        Proto keys = Proto.empty(), values = Proto.empty();
        for (int tag; (tag = source.tag()) != 0;) {
            switch (tag) {
                case 8 -> id = source.signed();
                case 18 -> keys = source.message();
                case 26 -> values = source.message();
                default -> source.skip(tag);
            }
        }
        Map<String, String> tags = tags(keys, values, table);
        if ("speed_camera".equals(tags.get("highway"))) cameras.put(id, new CameraNode(id, tags));
    }

    private void readDenseTags(Proto data, List<String> table) throws IOException {
        Proto ids = Proto.empty(), tags = Proto.empty();
        for (int tag; (tag = data.tag()) != 0;) {
            if (tag == 10) ids = data.message();
            else if (tag == 82) tags = data.message();
            else data.skip(tag);
        }
        long id = 0;
        while (ids.remaining() && tags.remaining()) {
            id += ids.signed();
            int key = tags.integer();
            if (key == 0) continue;
            var byName = new LinkedHashMap<String, String>();
            while (key != 0) {
                byName.put(table.get(key), table.get(tags.integer()));
                key = tags.integer();
            }
            if ("speed_camera".equals(byName.get("highway"))) cameras.put(id, new CameraNode(id, byName));
        }
    }

    private void readRelation(Proto data, List<String> table) throws IOException {
        long id = 0;
        Proto keys = Proto.empty(), values = Proto.empty(), refs = Proto.empty(), roles = Proto.empty(), types = Proto.empty();
        for (int tag; (tag = data.tag()) != 0;) {
            switch (tag) {
                case 8 -> id = data.value();
                case 18 -> keys = data.message();
                case 26 -> values = data.message();
                case 66 -> roles = data.message();
                case 74 -> refs = data.message();
                case 82 -> types = data.message();
                default -> data.skip(tag);
            }
        }
        var tags = tags(keys, values, table);
        String enforcement = tags.get("enforcement");
        if (!"enforcement".equals(tags.get("type")) ||
            (!"maxspeed".equals(enforcement) && !"average_speed".equals(enforcement))) return;
        var members = new ArrayList<Member>();
        long ref = 0;
        while (refs.remaining()) {
            ref += refs.signed();
            members.add(new Member(ref, types.integer(), table.get(roles.integer())));
        }
        relations.put(id, new Relation(id, tags, members));
    }

    private static Map<String, String> tags(Proto keys, Proto values, List<String> table) throws IOException {
        var result = new LinkedHashMap<String, String>();
        while (keys.remaining()) result.put(table.get(keys.integer()), table.get(values.integer()));
        return result;
    }

    private Point point(long id) {
        int index = coordinates.index(id);
        if (index < 0 || coordinates.latitudes[index] == 0) return null;
        return new Point(coordinates.latitudes[index], coordinates.longitudes[index]);
    }

    private static double distance(Point a, Point b) {
        var ratio = Math.cos(Math.toRadians((a.lat + (long)b.lat) / 2e7));
        return Math.hypot((b.lat - a.lat) * .01112, (b.lon - a.lon) * .01112 * ratio);
    }

    private void audit() {
        var shapes = new TreeMap<String, Integer>();
        for (Relation relation : relations.values()) {
            String roles = relation.members.stream().map(m -> m.role + ":" + m.type).sorted().toList().toString();
            shapes.merge(relation.tags.get("enforcement") + " " + roles, 1, Integer::sum);
        }
        long roadNodes = cameras.values().stream().filter(c -> waysByNode.containsKey(c.id)).count();
        long directionNodes = cameras.values().stream().filter(c -> c.tags.containsKey("direction")).count();
        System.out.printf("OSM %s: %d roads, %d camera nodes (%d on road, %d direction), %d relations%n",
            Instant.ofEpochSecond(revision), ways.size(), cameras.size(), roadNodes, directionNodes, relations.size());
        shapes.forEach((shape, count) -> System.out.println(count + " " + shape));
        for (Point target : List.of(new Point(547020703,252028926), new Point(547131405,252784159))) {
            cameras.values().stream().filter(c -> point(c.id) != null)
                .sorted(Comparator.comparingDouble(c -> distance(target, point(c.id)))).limit(3).forEach(c ->
                    System.out.printf("near %s: n%d %s %.0f m dir=%s roads=%s%n", target, c.id, point(c.id),
                        distance(target, point(c.id)), c.tags.get("direction"),
                        waysByNode.getOrDefault(c.id, List.of()).stream().map(Way::id).toList()));
            relations.values().stream().filter(r -> r.members.stream().anyMatch(m ->
                m.type == 0 && point(m.id) != null && distance(target, point(m.id)) <= 220))
                .forEach(r -> System.out.println("near " + target + ": r" + r.id + " " + r.tags + " " + r.members));
        }
        relations.values().stream().filter(r -> "average_speed".equals(r.tags.get("enforcement")))
            .limit(8).forEach(r -> System.out.println("average r" + r.id + " " + r.tags + " " + r.members));
        relations.values().stream().filter(r -> "maxspeed".equals(r.tags.get("enforcement")))
            .limit(4).forEach(r -> System.out.println("fixed r" + r.id + " " + r.tags + " " + r.members));
    }

    record Edge(Way way, int from, int to) {
        long start() { return way.refs()[from]; }
        long end() { return way.refs()[to]; }
        boolean forward() { return to > from; }
        String ref() { return way.id() + (forward() ? "+" : "-"); }
    }

    record Route(List<Edge> edges) {
        long start() { return edges.get(0).start(); }
        long end() { return edges.get(edges.size() - 1).end(); }
        Set<Long> wayIds() { return edges.stream().map(e -> e.way.id()).collect(Collectors.toSet()); }
    }

    record Projection(double offset, double error, Point location) {}
    record Fixed(String id, String record, long device, Route route, Projection projection, int limit, Edge markerRoad) {}
    record Section(String id, Route route, Route approach, Route departure, int limit) {}
    record Rejected(String id, String reason) {}

    private List<Edge> adjacent(long node, boolean incoming) {
        var result = new ArrayList<Edge>();
        for (Way way : waysByNode.getOrDefault(node, List.of())) {
            var refs = way.refs();
            for (int i = 0; i < refs.length; i++) {
                if (refs[i] != node) continue;
                if (i > 0) addEdge(result, way, i, i - 1, incoming);
                if (i + 1 < refs.length) addEdge(result, way, i, i + 1, incoming);
            }
        }
        return result.stream().distinct().toList();
    }

    private void addEdge(List<Edge> edges, Way way, int origin, int neighbor, boolean incoming) {
        var edge = incoming ? new Edge(way, neighbor, origin) : new Edge(way, origin, neighbor);
        if (drivable(edge) && point(edge.start()) != null && point(edge.end()) != null && edge.start() != edge.end()
            && distance(point(edge.start()), point(edge.end())) >= .25) edges.add(edge);
    }

    private static boolean drivable(Edge edge) {
        var tags = edge.way.tags();
        if (tags.containsKey("oneway:conditional") || "no".equals(tags.get("motor_vehicle")) ||
            "no".equals(tags.get("motorcar")) || "private".equals(tags.get("access"))) return false;
        return switch (tags.getOrDefault("oneway", "")) {
            case "yes", "1", "true" -> edge.forward();
            case "-1" -> !edge.forward();
            case "no", "0", "false" -> true;
            case "" -> edge.forward() || !"motorway".equals(tags.get("highway")) &&
                !"roundabout".equals(tags.get("junction")) && !"circular".equals(tags.get("junction"));
            default -> false;
        };
    }

    private static boolean sameRoad(Way a, Way b) {
        if (a.id() == b.id()) return true;
        String left = a.tags().get("ref"), right = b.tags().get("ref");
        if (left != null || right != null)
            return left != null && right != null && Arrays.stream(left.split(";")).anyMatch(
                value -> Arrays.stream(right.split(";")).anyMatch(other -> value.trim().equals(other.trim())));
        String leftName = a.tags().get("name"), rightName = b.tags().get("name");
        if (leftName != null || rightName != null) return leftName != null && leftName.equals(rightName);
        return a.tags().get("highway").equals(b.tags().get("highway"));
    }

    private double heading(Edge edge) {
        Point a = point(edge.start()), b = point(edge.end());
        return Math.toDegrees(Math.atan2((b.lon - a.lon) * Math.cos(Math.toRadians((a.lat + (long)b.lat) / 2e7)),
            b.lat - a.lat));
    }

    private static double angle(double from, double to) {
        return Math.abs((from - to + 540) % 360 - 180);
    }

    private List<Route> paths(long from, long to, Set<Long> sectionWays, double maxDistance) {
        if (from == to || from <= 0 || to <= 0 || point(from) == null || point(to) == null) return List.of();
        var found = new ArrayList<Route>();
        for (Edge start : adjacent(from, false)) {
            if (!sectionWays.isEmpty() && !sectionWays.contains(start.way.id())) continue;
            var visited = new HashSet<Long>();
            visited.add(from);
            var path = new ArrayList<Edge>();
            Edge edge = start;
            double traveled = 0;
            while (edge != null && visited.add(edge.end()) && path.size() < 10_000) {
                traveled += distance(point(edge.start()), point(edge.end()));
                if (traveled > maxDistance) break;
                path.add(edge);
                if (edge.end() == to) {
                    Route route = new Route(List.copyOf(path));
                    if (sectionWays.isEmpty() || route.wayIds().containsAll(sectionWays)) found.add(route);
                    break;
                }
                Edge previous = edge;
                var options = adjacent(edge.end(), false).stream()
                    .filter(next -> !visited.contains(next.end()))
                    .filter(next -> sectionWays.isEmpty() ? sameRoad(previous.way, next.way) &&
                        (previous.way.id() == next.way.id() || angle(heading(previous), heading(next)) < 55)
                        : sectionWays.contains(next.way.id()))
                    .toList();
                edge = options.size() == 1 ? options.get(0) : null;
            }
        }
        return found;
    }

    private Route extension(Edge anchor, boolean upstream, double target, Set<Long> avoid) {
        var edges = new ArrayList<Edge>();
        var visited = new HashSet<>(avoid);
        Edge current = anchor;
        double length = 0;
        while (length < target && edges.size() < 2_000) {
            Edge previous = current;
            long junction = upstream ? current.start() : current.end();
            var options = adjacent(junction, upstream).stream()
                .filter(edge -> !visited.contains(upstream ? edge.start() : edge.end()))
                .filter(edge -> sameRoad(previous.way, edge.way))
                .filter(edge -> edge.way.id() == previous.way.id() || angle(heading(previous), heading(edge)) < 40)
                .toList();
            if (options.size() != 1) break;
            current = options.get(0);
            edges.add(current);
            visited.add(upstream ? current.start() : current.end());
            length += distance(point(current.start()), point(current.end()));
        }
        if (upstream) java.util.Collections.reverse(edges);
        return edges.isEmpty() ? null : new Route(edges);
    }

    private Route extended(Route route, double upstream, double downstream) {
        var nodes = route.edges.stream().map(Edge::start).collect(Collectors.toCollection(HashSet::new));
        nodes.add(route.end());
        Route before = extension(route.edges.get(0), true, upstream, nodes);
        Route after = extension(route.edges.get(route.edges.size() - 1), false, downstream, nodes);
        var edges = new ArrayList<Edge>();
        if (before != null) edges.addAll(before.edges);
        edges.addAll(route.edges);
        if (after != null) edges.addAll(after.edges);
        return new Route(edges);
    }

    private Projection project(Route route, Point target) {
        if (target == null) return null;
        double traveled = 0;
        Projection best = null;
        for (Edge edge : route.edges) {
            Point from = point(edge.start()), to = point(edge.end());
            double longitudeScale = Math.cos(Math.toRadians(target.lat / 1e7));
            double dx = (to.lon - from.lon) * longitudeScale, dy = to.lat - from.lat;
            double x = (target.lon - from.lon) * longitudeScale, y = target.lat - from.lat;
            double fraction = Math.max(0, Math.min(1, (x * dx + y * dy) / (dx * dx + dy * dy)));
            double length = distance(from, to);
            double error = Math.hypot(x - fraction * dx, y - fraction * dy) * .01112;
            var projection = new Projection(traveled + length * fraction, error,
                new Point((int)Math.round(from.lat + fraction * (to.lat - from.lat)),
                    (int)Math.round(from.lon + fraction * (to.lon - from.lon))));
            if (best == null || error < best.error) best = projection;
            traveled += length;
        }
        return best;
    }

    private double length(Route route) {
        return route.edges.stream().mapToDouble(e -> distance(point(e.start()), point(e.end()))).sum();
    }

    private static long oneNode(Relation relation, String role) {
        var members = relation.members.stream().filter(member -> member.role.equals(role)).toList();
        return members.size() == 1 && members.get(0).type == 0 ? members.get(0).id : 0;
    }

    private static int limit(Map<String, String> tags) {
        String value = tags.getOrDefault("maxspeed", "");
        if (!value.matches("[0-9]{1,3}( km/h)?")) return 0;
        int kmh = Integer.parseInt(value.split(" ")[0]);
        return kmh >= 1 && kmh <= 150 ? kmh : 0;
    }

    private Fixed relationCamera(Relation relation) {
        long from = oneNode(relation, "from"), to = oneNode(relation, "to"), device = oneNode(relation, "device");
        if (from == 0 || device == 0 || point(device) == null) return null;
        if (to == 0) {
            if (relation.members.stream().anyMatch(m -> m.role.equals("to"))) return null;
            // OSM only allows omitting the to node when the device is on the same road way.
            var deviceWays = waysByNode.getOrDefault(device, List.of());
            var common = waysByNode.getOrDefault(from, List.of()).stream().filter(deviceWays::contains).toList();
            if (common.size() != 1) return null;
            to = device;
        }
        Point camera = point(device), destination = point(to);
        var matching = paths(from, to, Set.of(), 1_400).stream().filter(route -> {
            Projection marker = project(route, camera);
            return marker.error <= 25 && marker.offset > 1 && (marker.offset < length(route) - 0.25 || distance(destination, camera) < 3.0) &&
                distance(point(route.start()), camera) > 1.0;
        }).toList();
        if (matching.size() != 1) return null;
        return fixed("r" + relation.id, "r" + relation.id + ",n" + device, device,
            matching.get(0), 1_125, limit(relation.tags));
    }

    private Fixed fixed(String id, String source, long device, Route seed, double upstream, int speedLimit) {
        Point original = point(device);
        Projection onSeed = project(seed, original);
        if (onSeed == null || onSeed.error > 25) return null;
        Route route = extended(seed, Math.max(0, upstream - onSeed.offset), 110);
        Projection marker = project(route, onSeed.location);
        if (marker == null || marker.offset < 1 || marker.offset >= length(route) - 3) return null;
        double along = 0;
        for (Edge edge : route.edges) {
            along += distance(point(edge.start()), point(edge.end()));
            if (marker.offset <= along + .01) return new Fixed(id, source, device, route, marker, speedLimit, edge);
        }
        return null;
    }

    private static Double facing(String value) {
        if (value == null) return null;
        var directions = List.of("N", "NE", "E", "SE", "S", "SW", "W", "NW");
        int index = directions.indexOf(value.toUpperCase(java.util.Locale.ROOT));
        if (index >= 0) return index * 45.0;
        try {
            double degrees = Double.parseDouble(value);
            return degrees >= 0 && degrees < 360 ? degrees : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Fixed standalone(CameraNode camera) {
        String reported = camera.tags.get("direction");
        Double facing = facing(reported);
        if (reported != null && facing == null) return null;
        var candidates = new ArrayList<Route>();
        for (Edge before : adjacent(camera.id, true)) {
            for (Edge after : adjacent(camera.id, false)) {
                if (before.start() == after.end() || !sameRoad(before.way, after.way) ||
                    angle(heading(before), heading(after)) > 40) continue;
                // direction describes which way the camera faces, towards the approaching driver.
                if (facing != null && angle(facing, (heading(before) + 360) % 360 - 180) > 40) continue;
                candidates.add(new Route(List.of(before, after)));
            }
        }
        if (candidates.size() != 1) return null;
        Route seed = candidates.get(0);
        if (facing == null && drivable(new Edge(seed.edges.get(0).way, seed.edges.get(0).to, seed.edges.get(0).from))) return null;
        return fixed("n" + camera.id, "n" + camera.id, camera.id, seed, 1_125, limit(camera.tags));
    }

    private Section averageSection(Relation relation) {
        long from = oneNode(relation, "from"), to = oneNode(relation, "to");
        if (from == 0 || to == 0 || relation.members.stream().anyMatch(m -> m.role.equals("section") && m.type != 1)) return null;
        var sectionWays = relation.members.stream().filter(m -> m.role.equals("section")).map(Member::id).collect(Collectors.toSet());
        if (sectionWays.isEmpty() || sectionWays.stream().anyMatch(id -> !ways.containsKey(id))) return null;
        var routes = paths(from, to, sectionWays, 100_000);
        if (routes.size() != 1 || length(routes.get(0)) < 20) return null;
        Route route = routes.get(0);
        for (Member device : relation.members) {
            if (!device.role.equals("device")) continue;
            Projection position = device.type == 0 ? project(route, point(device.id)) : null;
            if (position == null || position.error > 45) return null;
        }
        var excluded = route.edges.stream().map(Edge::end).collect(Collectors.toSet());
        Route approach = extension(route.edges.get(0), true, 1_120, excluded);
        excluded.add(route.start());
        Route departure = extension(route.edges.get(route.edges.size() - 1), false, 200, excluded);
        return new Section("r" + relation.id, route, approach, departure, limit(relation.tags));
    }

    private boolean duplicate(Fixed a, Fixed b) {
        boolean sameDirection = a.markerRoad.ref().equals(b.markerRoad.ref()) ||
            a.route.edges.stream().anyMatch(e -> e.ref().equals(b.markerRoad.ref())) &&
            b.route.edges.stream().anyMatch(e -> e.ref().equals(a.markerRoad.ref()));
        return sameDirection && (a.device == b.device || distance(a.projection.location, b.projection.location) <= 5);
    }

    private String route(Route route) {
        if (route == null) return "-\t-";
        var directions = route.edges.stream().map(Edge::ref).distinct().collect(Collectors.joining(","));
        var vertices = new StringBuilder(pointText(point(route.start())));
        for (Edge edge : route.edges) vertices.append(';').append(pointText(point(edge.end())));
        return directions + "\t" + vertices;
    }

    private static String pointText(Point point) {
        return point == null ? "-" : point.lat + "," + point.lon;
    }

    private static String speed(int kmh) { return kmh > 0 ? String.valueOf(kmh) : "-"; }

    private static String encoded(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void write(Path output) throws IOException {
        var fixed = new ArrayList<Fixed>();
        var sections = new ArrayList<Section>();
        var rejected = new ArrayList<Rejected>();
        var relationDevices = new HashSet<Long>();
        int fixedRelations = 0, averageRelations = 0;
        for (Relation relation : relations.values()) {
            boolean average = "average_speed".equals(relation.tags.get("enforcement"));
            relation.members.stream().filter(m -> m.type == 0 &&
                (m.role.equals("device") || average && (m.role.equals("from") || m.role.equals("to"))))
                .forEach(m -> relationDevices.add(m.id));
            if (average) {
                averageRelations++;
                var section = averageSection(relation);
                if (section == null) rejected.add(new Rejected("r" + relation.id, "Trūksta vientiso kryptinio ruožo arba vartų"));
                else if (sections.stream().anyMatch(other -> other.route.edges.equals(section.route.edges)))
                    rejected.add(new Rejected(section.id, "Dubliuotas kryptinis ruožas"));
                else sections.add(section);
            } else {
                fixedRelations++;
                var camera = relationCamera(relation);
                if (camera == null) rejected.add(new Rejected("r" + relation.id, "Neįrodyta matuoklio vieta ir kryptinė važiuojamoji dalis"));
                else if (fixed.stream().anyMatch(other -> duplicate(other, camera)))
                    rejected.add(new Rejected(camera.id, "Dubliuotas tos krypties matuoklis"));
                else fixed.add(camera);
            }
        }
        for (CameraNode node : cameras.values()) {
            if (relationDevices.contains(node.id)) {
                rejected.add(new Rejected("n" + node.id, "Tašką aprašo kontrolės ryšys"));
                continue;
            }
            var camera = standalone(node);
            if (camera == null) rejected.add(new Rejected("n" + node.id, "Neįrodyta savarankiško taško važiuojamoji dalis ir kryptis"));
            else if (fixed.stream().anyMatch(other -> duplicate(other, camera)))
                rejected.add(new Rejected(camera.id, "Dubliuotas tos krypties matuoklis"));
            else fixed.add(camera);
        }
        if (fixed.isEmpty() && sections.isEmpty()) throw new IOException("No validated enforcement paths");
        Files.createDirectories(output.toAbsolutePath().getParent());
        Path temporary = output.resolveSibling(output.getFileName() + ".part");
        try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
            writer.write("OSM-ENFORCEMENT\t1\t" + revision + "\t" + cameras.size() + "\t" +
                fixedRelations + "\t" + averageRelations + "\n");
            for (CameraNode node : cameras.values()) writer.write("N\t" + node.id + "\t" + pointText(point(node.id)) +
                "\t" + encoded(node.tags.getOrDefault("direction", "")) + "\n");
            var members = new java.util.TreeSet<Long>();
            for (Relation relation : relations.values()) {
                String geometry = relation.members.stream().map(m -> {
                    if (m.type == 1) members.add(m.id);
                    return encoded(m.role) + ":" + m.type + ":" + m.id + ":" + (m.type == 0 ? pointText(point(m.id)) : "-");
                }).collect(Collectors.joining(";"));
                writer.write("R\t" + relation.id + "\t" + relation.tags.get("enforcement") + "\t" + geometry + "\n");
            }
            for (long id : members) {
                Way way = ways.get(id);
                String points = way == null ? "-" : Arrays.stream(way.refs()).mapToObj(ref -> pointText(point(ref)))
                    .collect(Collectors.joining(";"));
                writer.write("W\t" + id + "\t" + points + "\n");
            }
            for (Fixed camera : fixed) writer.write("F\t" + camera.id + "\t" + camera.record + "\t" +
                String.format(java.util.Locale.ROOT, "%.3f", camera.projection.offset) + "\t" + speed(camera.limit) +
                "\t" + route(camera.route) + "\n");
            for (Section section : sections) writer.write("S\t" + section.id + "\t" + section.id + "\t" + speed(section.limit) +
                "\t" + route(section.route) + "\t" + route(section.approach) + "\t" + route(section.departure) + "\n");
            for (Rejected item : rejected) writer.write("X\t" + item.id + "\t" + item.reason + "\n");
            writer.write("END\t" + fixed.size() + "\t" + sections.size() + "\t" + rejected.size() + "\n");
        }
        Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        System.out.printf("Accepted %d fixed cameras, %d directed average sections, %d rejected, %d bytes%n",
            fixed.size(), sections.size(), rejected.size(), Files.size(output));
        rejected.stream().collect(Collectors.groupingBy(Rejected::reason, TreeMap::new, Collectors.counting()))
            .forEach((reason, count) -> System.out.printf("%d %s%n", count, reason));
        for (Point target : List.of(new Point(547020703,252028926), new Point(547131405,252784159))) {
            fixed.stream().filter(camera -> distance(point(camera.device), target) < 200).forEach(camera ->
                System.out.println("Usable Vilnius " + camera.id + " " + point(camera.device) + " " +
                    camera.markerRoad.ref() + " heading=" + heading(camera.markerRoad) + " " + camera.markerRoad.way.tags()));
        }
        sections.stream().filter(section -> point(section.route.start()).lat > 546_500_000 &&
                point(section.route.start()).lat < 547_300_000 && point(section.route.start()).lon > 251_600_000 &&
                point(section.route.start()).lon < 252_300_000)
            .forEach(section -> System.out.println("Western Vilnius " + section.id + " from " + point(section.route.start()) +
                " to " + point(section.route.end()) + " " + Math.round(length(section.route)) + " m " +
                section.route.edges.get(0).way.tags()));
    }
}

