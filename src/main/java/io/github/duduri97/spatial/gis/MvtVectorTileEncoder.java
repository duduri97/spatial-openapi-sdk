package io.github.duduri97.spatial.gis;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java Mapbox Vector Tile (MVT v2.1) binary Protobuf encoder.
 * Encodes WGS84 Point and LineString features into tile-local integer coordinates (extent=4096)
 * using zigzag delta encoding and MVT MoveTo/LineTo command integers with zero external dependencies.
 */
public final class MvtVectorTileEncoder {

    public static final int EXTENT = 4096;
    private static final int CMD_MOVE_TO = 1;
    private static final int CMD_LINE_TO = 2;
    private static final int GEOM_POINT = 1;
    private static final int GEOM_LINESTRING = 2;

    private MvtVectorTileEncoder() {
    }

    public record TileBounds(double minLon, double minLat, double maxLon, double maxLat) {
        public int toTileX(double lon) {
            double norm = (lon - minLon) / Math.max(1e-9, maxLon - minLon);
            return (int) Math.round(norm * EXTENT);
        }

        public int toTileY(double lat) {
            // Web Mercator Y grows southward in slippy tiles (0 at top/north, EXTENT at bottom/south)
            double yTop = mercatorY(maxLat);
            double yBot = mercatorY(minLat);
            double yVal = mercatorY(lat);
            double norm = (yTop - yVal) / Math.max(1e-9, yTop - yBot);
            return (int) Math.round(norm * EXTENT);
        }

        private static double mercatorY(double latDeg) {
            double clamped = Math.max(-85.05112878, Math.min(85.05112878, latDeg));
            double rad = Math.toRadians(clamped);
            return Math.log(Math.tan(Math.PI / 4.0 + rad / 2.0));
        }
    }

    public static TileBounds tileBoundsWgs84(int z, int x, int y) {
        double n = Math.pow(2.0, z);
        double minLon = (x / n) * 360.0 - 180.0;
        double maxLon = ((x + 1) / n) * 360.0 - 180.0;
        double maxLat = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * y / n))));
        double minLat = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * (y + 1) / n))));
        return new TileBounds(minLon, minLat, maxLon, maxLat);
    }

    public record MvtPointFeature(long id, double lon, double lat, Map<String, Object> properties) {
    }

    public record MvtLineFeature(long id, List<double[]> lonLatPoints, Map<String, Object> properties) {
    }

    public static byte[] encodeTile(
            TileBounds bounds,
            String pointLayerName,
            List<MvtPointFeature> points,
            String lineLayerName,
            List<MvtLineFeature> lines) {
        ByteArrayOutputStream tileOut = new ByteArrayOutputStream(512);
        if (points != null && !points.isEmpty()) {
            byte[] layerBytes = encodePointLayer(bounds, pointLayerName, points);
            writeLengthDelimited(tileOut, 3, layerBytes);
        }
        if (lines != null && !lines.isEmpty()) {
            byte[] layerBytes = encodeLineLayer(bounds, lineLayerName, lines);
            writeLengthDelimited(tileOut, 3, layerBytes);
        }
        return tileOut.toByteArray();
    }

    private static byte[] encodePointLayer(TileBounds bounds, String name, List<MvtPointFeature> features) {
        LayerDictionary dict = new LayerDictionary();
        List<byte[]> encodedFeatures = new ArrayList<>(features.size());
        for (MvtPointFeature pf : features) {
            int tx = bounds.toTileX(pf.lon());
            int ty = bounds.toTileY(pf.lat());
            List<Integer> geom = List.of(command(CMD_MOVE_TO, 1), zigzag(tx), zigzag(ty));
            encodedFeatures.add(encodeFeature(pf.id(), GEOM_POINT, geom, pf.properties(), dict));
        }
        return encodeLayerBytes(name, encodedFeatures, dict);
    }

    private static byte[] encodeLineLayer(TileBounds bounds, String name, List<MvtLineFeature> features) {
        LayerDictionary dict = new LayerDictionary();
        List<byte[]> encodedFeatures = new ArrayList<>(features.size());
        for (MvtLineFeature lf : features) {
            List<double[]> pts = lf.lonLatPoints();
            if (pts == null || pts.size() < 2) {
                continue;
            }
            List<Integer> geom = new ArrayList<>(pts.size() * 2 + 2);
            int prevX = 0;
            int prevY = 0;
            int x0 = bounds.toTileX(pts.get(0)[0]);
            int y0 = bounds.toTileY(pts.get(0)[1]);
            geom.add(command(CMD_MOVE_TO, 1));
            geom.add(zigzag(x0 - prevX));
            geom.add(zigzag(y0 - prevY));
            prevX = x0;
            prevY = y0;

            geom.add(command(CMD_LINE_TO, pts.size() - 1));
            for (int i = 1; i < pts.size(); i++) {
                int xi = bounds.toTileX(pts.get(i)[0]);
                int yi = bounds.toTileY(pts.get(i)[1]);
                geom.add(zigzag(xi - prevX));
                geom.add(zigzag(yi - prevY));
                prevX = xi;
                prevY = yi;
            }
            encodedFeatures.add(encodeFeature(lf.id(), GEOM_LINESTRING, geom, lf.properties(), dict));
        }
        return encodeLayerBytes(name, encodedFeatures, dict);
    }

    private static byte[] encodeFeature(
            long id,
            int geomType,
            List<Integer> geometryInts,
            Map<String, Object> props,
            LayerDictionary dict) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        if (id > 0) {
            writeTag(out, 1, 0);
            writeVarint(out, id);
        }
        if (props != null && !props.isEmpty()) {
            ByteArrayOutputStream tagsBuf = new ByteArrayOutputStream(32);
            for (Map.Entry<String, Object> entry : props.entrySet()) {
                if (entry.getValue() == null) {
                    continue;
                }
                int keyIdx = dict.keyIndex(entry.getKey());
                int valIdx = dict.valueIndex(entry.getValue());
                writeVarint(tagsBuf, keyIdx);
                writeVarint(tagsBuf, valIdx);
            }
            if (tagsBuf.size() > 0) {
                writeLengthDelimited(out, 2, tagsBuf.toByteArray());
            }
        }
        writeTag(out, 3, 0);
        writeVarint(out, geomType);

        ByteArrayOutputStream geomBuf = new ByteArrayOutputStream(geometryInts.size() * 3);
        for (int g : geometryInts) {
            writeVarint(geomBuf, Integer.toUnsignedLong(g));
        }
        writeLengthDelimited(out, 4, geomBuf.toByteArray());
        return out.toByteArray();
    }

    private static byte[] encodeLayerBytes(String name, List<byte[]> encodedFeatures, LayerDictionary dict) {
        ByteArrayOutputStream layer = new ByteArrayOutputStream(256);
        writeTag(layer, 15, 0);
        writeVarint(layer, 2); // MVT spec version 2
        writeLengthDelimited(layer, 1, name.getBytes(StandardCharsets.UTF_8));
        for (byte[] feat : encodedFeatures) {
            writeLengthDelimited(layer, 2, feat);
        }
        for (String key : dict.keys) {
            writeLengthDelimited(layer, 3, key.getBytes(StandardCharsets.UTF_8));
        }
        for (Object val : dict.values) {
            writeLengthDelimited(layer, 4, encodeValue(val));
        }
        writeTag(layer, 5, 0);
        writeVarint(layer, EXTENT);
        return layer.toByteArray();
    }

    private static byte[] encodeValue(Object val) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16);
        if (val instanceof Number num) {
            if (val instanceof Integer || val instanceof Long) {
                writeTag(out, 6, 0);
                writeVarint(out, zigzag64(num.longValue()));
            } else {
                writeTag(out, 3, 1); // wire type 1 = 64-bit double
                long bits = Double.doubleToRawLongBits(num.doubleValue());
                for (int i = 0; i < 8; i++) {
                    out.write((int) ((bits >>> (8 * i)) & 0xFF));
                }
            }
        } else {
            writeLengthDelimited(out, 1, String.valueOf(val).getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static int command(int id, int count) {
        return (id & 0x7) | (count << 3);
    }

    private static int zigzag(int n) {
        return (n << 1) ^ (n >> 31);
    }

    private static long zigzag64(long n) {
        return (n << 1) ^ (n >> 63);
    }

    private static void writeTag(ByteArrayOutputStream out, int fieldNumber, int wireType) {
        writeVarint(out, ((long) fieldNumber << 3) | wireType);
    }

    private static void writeLengthDelimited(ByteArrayOutputStream out, int fieldNumber, byte[] bytes) {
        writeTag(out, fieldNumber, 2);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static final class LayerDictionary {
        private final Map<String, Integer> keyMap = new LinkedHashMap<>();
        private final List<String> keys = new ArrayList<>();
        private final Map<Object, Integer> valMap = new LinkedHashMap<>();
        private final List<Object> values = new ArrayList<>();

        int keyIndex(String key) {
            return keyMap.computeIfAbsent(key, k -> {
                int idx = keys.size();
                keys.add(k);
                return idx;
            });
        }

        int valueIndex(Object val) {
            return valMap.computeIfAbsent(val, v -> {
                int idx = values.size();
                values.add(v);
                return idx;
            });
        }
    }
}
