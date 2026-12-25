package lt.vaidas.kelioneskydelis;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

/** Builds a random-access offline road pack from Geofabrik's public OSM PBF extract. */
class OsmRoadPack {
    private static final URI SOURCE = URI.create("https://download.geofabrik.de/europe/lithuania-latest.osm.pbf");
    private static final int CELL = 400_000; // .04 degrees, with E7 coordinates
    private static final int MAGIC = 0x4b534c54;
    private static final Set<String> HIGHWAYS = new HashSet<>(Arrays.asList(
        "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential",
        "service", "living_street", "track", "road", "motorway_link", "trunk_link", "primary_link",
        "secondary_link", "tertiary_link"
    ));
    private static final Set<String> ROAD_TAGS = new HashSet<>(Arrays.asList(
        "highway", "junction", "oneway", "oneway:conditional", "access", "access:conditional",
        "vehicle", "vehicle:conditional", "motor_vehicle", "motor_vehicle:conditional",
        "motorcar", "motorcar:conditional"
    ));

    record Way(long id, long[] refs, Map<String, String> tags) {}
    record Cell(int row, int column) {}
    record Block(List<String> strings, List<Proto> groups, int granularity, long latOffset, long lonOffset) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3) {
            throw new IllegalArgumentException("Usage: OsmRoadPack <cached .osm.pbf> <output .bin> [--refresh]");
        }
        Path input = Paths.get(args[0]);
        Path output = Paths.get(args[1]);
        if (!Files.exists(input) || args.length == 3 && args[2].equals("--refresh")) download(input);
        convert(input, output);
    }

    static void convert(Path input, Path output) throws IOException {
        List<Way> ways = new ArrayList<>();
        Map<Map<String, String>, Map<String, String>> tagSets = new HashMap<>();
        long date = scan(input, true, block -> readWays(block, ways, tagSets));
        tagSets.clear();
        if (date <= 0 || ways.isEmpty()) throw new IOException("No dated OSM roads in extract");
        NodeCoordinates nodes = new NodeCoordinates(ways);
        scan(input, false, block -> readNodes(block, nodes));

        Map<Cell, List<Way>> grid = new LinkedHashMap<>();
        int coveredWays = 0;
        for (Way way : ways) {
            int south = Integer.MAX_VALUE, north = Integer.MIN_VALUE;
            int west = Integer.MAX_VALUE, east = Integer.MIN_VALUE;
            boolean complete = true;
            for (long ref : way.refs) {
                int i = nodes.index(ref);
                if (nodes.latitudes[i] == 0) { complete = false; break; }
                south = Math.min(south, nodes.latitudes[i]);
                north = Math.max(north, nodes.latitudes[i]);
                west = Math.min(west, nodes.longitudes[i]);
                east = Math.max(east, nodes.longitudes[i]);
            }
            if (complete && (south < 530_000_000 || north > 575_000_000 ||
                west < 195_000_000 || east > 285_000_000)) {
                throw new IOException("Extract is outside Lithuania");
            }
            if (!complete) continue;
            coveredWays++;
            for (int row = Math.floorDiv(south - 3200, CELL); row <= Math.floorDiv(north + 3200, CELL); row++) {
                for (int col = Math.floorDiv(west - 6000, CELL); col <= Math.floorDiv(east + 6000, CELL); col++) {
                    grid.computeIfAbsent(new Cell(row, col), k -> new ArrayList<>()).add(way);
                }
            }
        }
        if (coveredWays < ways.size() * .98) throw new IOException("Extract has incomplete road geometry");
        writePack(output, date, grid, nodes);
        System.out.printf("OpenStreetMap %s, %,d ways, %,d cells, %,d bytes%n",
            Instant.ofEpochSecond(date), coveredWays, grid.size(), Files.size(output));
    }

    private static void download(Path input) throws Exception {
        Files.createDirectories(input.toAbsolutePath().getParent());
        Path temporary = input.resolveSibling(input.getFileName() + ".part");
        var connection = SOURCE.toURL().openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        connection.setRequestProperty("User-Agent", "KelionesSkydelis/0.6 (offline OSM extract)");
        try (var source = connection.getInputStream()) {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(temporary, input, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writePack(Path output, long date, Map<Cell, List<Way>> tiles, NodeCoordinates nodes)
        throws IOException {
        Files.createDirectories(output.toAbsolutePath().getParent());
        Path temporary = output.resolveSibling(output.getFileName() + ".part");
        try (var file = new RandomAccessFile(temporary.toFile(), "rw")) {
            file.setLength(0);
            file.writeInt(MAGIC);
            file.writeLong(date);
            file.writeInt(tiles.size());
            int indexOffset = 16;
            int dataOffset = 16 + 16 * tiles.size();
            for (var cell : tiles.entrySet()) {
                checkInterrupted();
                var bytes = new ByteArrayOutputStream();
                try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
                    out.writeInt(cell.getValue().size());
                    for (Way way : cell.getValue()) {
                        out.writeLong(way.id);
                        out.writeShort(way.tags.size());
                        for (var tag : way.tags.entrySet()) {
                            out.writeUTF(tag.getKey());
                            out.writeUTF(tag.getValue());
                        }
                        out.writeShort(way.refs.length);
                        for (long ref : way.refs) {
                            int i = nodes.index(ref);
                            out.writeInt(nodes.latitudes[i]);
                            out.writeInt(nodes.longitudes[i]);
                        }
                    }
                }
                file.seek(indexOffset);
                file.writeInt(cell.getKey().row);
                file.writeInt(cell.getKey().column);
                file.writeInt(dataOffset);
                file.writeInt(bytes.size());
                file.seek(dataOffset);
                file.write(bytes.toByteArray());
                indexOffset += 16;
                dataOffset = Math.addExact(dataOffset, bytes.size());
            }
        }
        Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
    }

    interface BlockReader { void read(Block block) throws IOException; }

    private static long scan(Path path, boolean withTags, BlockReader reader) throws IOException {
        return scan(path, withTags, false, reader);
    }

    static long scanAllTags(Path path, BlockReader reader) throws IOException {
        return scan(path, true, true, reader);
    }

    private static long scan(Path path, boolean withTags, boolean allTags, BlockReader reader) throws IOException {
        long date = 0;
        try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            while (true) {
                checkInterrupted();
                int first = input.read();
                if (first == -1) break;
                int headerSize = first << 24 | input.readUnsignedByte() << 16 |
                    input.readUnsignedByte() << 8 | input.readUnsignedByte();
                if (headerSize < 1 || headerSize > 65_536) throw new IOException("Invalid PBF blob header");
                var header = new Proto(exact(input, headerSize));
                String type = null;
                int blobSize = 0;
                for (int tag; (tag = header.tag()) != 0;) {
                    if (tag == 10) type = header.text();
                    else if (tag == 24) blobSize = header.integer();
                    else header.skip(tag);
                }
                if (blobSize < 1 || blobSize > 33_554_432) throw new IOException("Invalid PBF blob");
                Proto data = unpack(exact(input, blobSize));
                if ("OSMHeader".equals(type)) {
                    for (int tag; (tag = data.tag()) != 0;) {
                        if (tag == (32 << 3)) date = data.value();
                        else data.skip(tag);
                    }
                } else if ("OSMData".equals(type)) {
                    reader.read(block(data, withTags, allTags));
                }
            }
        }
        return date;
    }

    private static byte[] exact(DataInputStream input, int length) throws IOException {
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return bytes;
    }

    private static Proto unpack(byte[] data) throws IOException {
        var fields = new Proto(data);
        int rawSize = 0;
        Proto compressed = null;
        for (int tag; (tag = fields.tag()) != 0;) {
            switch (tag) {
                case 10 -> { return fields.message(); }
                case 16 -> rawSize = fields.integer();
                case 26 -> compressed = fields.message();
                default -> fields.skip(tag);
            }
        }
        if (compressed == null || rawSize < 1 || rawSize > 33_554_432) {
            throw new IOException("Unsupported or oversized PBF blob");
        }
        var bytes = new ByteArrayInputStream(compressed.data, compressed.position, compressed.end - compressed.position);
        var inflater = new java.util.zip.Inflater();
        try (var zlib = new DataInputStream(new InflaterInputStream(bytes, inflater, 16_384))) {
            byte[] expanded = exact(zlib, rawSize);
            if (zlib.read() != -1) throw new IOException("Incorrect PBF blob size");
            return new Proto(expanded);
        } finally {
            inflater.end();
        }
    }

    private static Block block(Proto fields, boolean withTags, boolean allTags) throws IOException {
        List<String> strings = new ArrayList<>();
        List<Proto> groups = new ArrayList<>();
        Proto table = null;
        int granularity = 100;
        long latOffset = 0, lonOffset = 0;
        for (int tag; (tag = fields.tag()) != 0;) {
            switch (tag) {
                case 10 -> table = fields.message();
                case 18 -> groups.add(fields.message());
                case 136 -> granularity = fields.integer();
                case 152 -> latOffset = fields.value();
                case 160 -> lonOffset = fields.value();
                default -> fields.skip(tag);
            }
        }
        if (withTags && table != null && (allTags || groups.stream().anyMatch(Proto::startsWithWay))) {
            for (int entry; (entry = table.tag()) != 0;) {
                if (entry == 10) strings.add(table.text());
                else table.skip(entry);
            }
        }
        return new Block(strings, groups, granularity, latOffset, lonOffset);
    }

    private static void readWays(Block block, List<Way> output,
                                 Map<Map<String, String>, Map<String, String>> tagSets) throws IOException {
        readWays(block, output, tagSets, false);
    }

    static void readWays(Block block, List<Way> output,
                         Map<Map<String, String>, Map<String, String>> tagSets, boolean enforcementTags) throws IOException {
        for (Proto group : block.groups) {
            for (int tag; (tag = group.tag()) != 0;) {
                if (tag != 26) { group.skip(tag); continue; }
                var way = group.message();
                long id = 0;
                Proto key = Proto.empty(), value = Proto.empty(), refs = Proto.empty();
                for (int field; (field = way.tag()) != 0;) {
                    switch (field) {
                        case 8 -> id = way.value();
                        case 18 -> key = way.message();
                        case 26 -> value = way.message();
                        case 66 -> refs = way.message();
                        default -> way.skip(field);
                    }
                }
                var tags = new LinkedHashMap<String, String>();
                while (key.remaining()) {
                    String name = block.strings.get(key.integer());
                    int text = value.integer();
                    if (ROAD_TAGS.contains(name) || name.equals("maxspeed") || name.startsWith("maxspeed:") ||
                        enforcementTags && (name.equals("ref") || name.equals("name") || name.equals("junction"))) {
                        tags.put(name, block.strings.get(text));
                    }
                }
                if (!HIGHWAYS.contains(tags.getOrDefault("highway", ""))) continue;
                long[] nodes = new long[16];
                int count = 0;
                long previous = 0;
                while (refs.remaining()) {
                    previous += refs.signed();
                    if (count == nodes.length) nodes = Arrays.copyOf(nodes, count * 2);
                    nodes[count++] = previous;
                }
                if (count >= 2 && count <= 65_535) {
                    var sharedTags = tagSets.putIfAbsent(tags, tags);
                    output.add(new Way(id, Arrays.copyOf(nodes, count), sharedTags != null ? sharedTags : tags));
                }
            }
        }
    }

    static void readCoordinates(Path path, NodeCoordinates output) throws IOException {
        scan(path, false, block -> readNodes(block, output));
    }

    private static void readNodes(Block block, NodeCoordinates output) throws IOException {
        for (Proto group : block.groups) {
            for (int tag; (tag = group.tag()) != 0;) {
                if (tag == 10) {
                    var node = group.message();
                    long id = 0, lat = 0, lon = 0;
                    for (int field; (field = node.tag()) != 0;) {
                        switch (field) {
                            case 8 -> id = node.signed();
                            case 64 -> lat = node.signed();
                            case 72 -> lon = node.signed();
                            default -> node.skip(field);
                        }
                    }
                    output.store(id, block, lat, lon);
                } else if (tag == 18) {
                    var dense = group.message();
                    Proto idValues = Proto.empty(), latValues = Proto.empty(), lonValues = Proto.empty();
                    for (int field; (field = dense.tag()) != 0;) {
                        switch (field) {
                            case 10 -> idValues = dense.message();
                            case 66 -> latValues = dense.message();
                            case 74 -> lonValues = dense.message();
                            default -> dense.skip(field);
                        }
                    }
                    long id = 0, lat = 0, lon = 0;
                    while (idValues.remaining()) {
                        id += idValues.signed();
                        lat += latValues.signed();
                        lon += lonValues.signed();
                        output.store(id, block, lat, lon);
                    }
                } else group.skip(tag);
            }
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    static final class NodeCoordinates {
        final long[] ids;
        final int count;
        final int[] latitudes;
        final int[] longitudes;

        NodeCoordinates(List<Way> ways) throws IOException {
            long size = 0;
            for (Way way : ways) size += way.refs.length;
            if (size > 6_000_000) throw new IOException("Oversized Lithuania road network");
            ids = new long[(int) size];
            int cursor = 0;
            for (Way way : ways) {
                System.arraycopy(way.refs, 0, ids, cursor, way.refs.length);
                cursor += way.refs.length;
            }
            Arrays.sort(ids);
            int unique = 0;
            for (long id : ids) {
                if (unique == 0 || ids[unique - 1] != id) ids[unique++] = id;
            }
            count = unique;
            latitudes = new int[count];
            longitudes = new int[count];
        }

        int index(long id) {
            return Arrays.binarySearch(ids, 0, count, id);
        }

        void store(long id, Block block, long lat, long lon) {
            int i = index(id);
            if (i < 0) return;
            latitudes[i] = (int) ((block.latOffset + block.granularity * lat) / 100);
            longitudes[i] = (int) ((block.lonOffset + block.granularity * lon) / 100);
        }
    }

    static class Proto {
        private static final Proto EMPTY = new Proto(new byte[0]);
        final byte[] data;
        final int end;
        int position;
        Proto(byte[] data) { this(data, 0, data.length); }
        Proto(byte[] data, int start, int end) { this.data = data; this.position = start; this.end = end; }
        static Proto empty() { return EMPTY; }
        boolean remaining() { return position < end; }
        boolean startsWithWay() {
            try {
                var copy = new Proto(data, position, end);
                for (int tag; (tag = copy.tag()) != 0;) {
                    if (tag == 26) return true;
                    copy.skip(tag);
                }
            } catch (IOException ignored) {
                // The actual block reader will reject the malformed field.
            }
            return false;
        }
        int tag() throws IOException { return remaining() ? integer() : 0; }
        int integer() throws IOException { return (int) value(); }
        long signed() throws IOException {
            long raw = value();
            return (raw >>> 1) ^ -(raw & 1);
        }
        long value() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64 && remaining(); shift += 7) {
                int b = data[position++] & 255;
                result |= (long)(b & 127) << shift;
                if ((b & 128) == 0) return result;
            }
            throw new EOFException("Incomplete PBF field");
        }
        Proto message() throws IOException {
            int size = integer();
            int start = position;
            advance(size);
            return new Proto(data, start, position);
        }
        String text() throws IOException {
            int size = integer();
            int start = position;
            advance(size);
            return new String(data, start, size, java.nio.charset.StandardCharsets.UTF_8);
        }
        void skip(int tag) throws IOException {
            switch (tag & 7) {
                case 0 -> value();
                case 1 -> advance(8);
                case 2 -> advance(integer());
                case 5 -> advance(4);
                default -> throw new IOException("Unsupported PBF field");
            }
        }
        void advance(int size) throws IOException {
            if (size < 0 || size > end - position) throw new EOFException("Incomplete PBF block");
            position += size;
        }
    }
}

