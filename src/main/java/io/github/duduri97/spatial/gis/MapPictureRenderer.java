package io.github.duduri97.spatial.gis;

import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Draws the features of a MapView as PNG. Up to 2,000 are drawn one by one, up to 300 with the names that find room.
 * More than that would only cover each other: then every 7.5 to 15 pixels get one dot, larger and stronger
 * the more features there are.
 */
@Component
public class MapPictureRenderer {

    static final int MAX_SINGLE_FEATURES = 2_000;
    private static final int MAX_NAMED_FEATURES = 300;
    static final int HALO_RADIUS = 12;
    private static final int SYMBOL_RADIUS = 6;
    private static final int MARGIN_PIXELS = HALO_RADIUS + 4;
    private static final int LABEL_HEIGHT = 16;
    private static final int LABEL_GAP = 8;

    private static final Color BACKGROUND = new Color(15, 23, 42);
    private static final Color LABEL_BACKGROUND = new Color(15, 23, 42, 210);
    private static final Color LABEL_TEXT = new Color(248, 250, 252);
    private static final Font LABEL_FONT = new Font("SansSerif", Font.BOLD, 11);

    /** Zoomed in further than this, a dashed outline would be made of very many dashes outside the picture. */
    private static final double MAX_OUTLINE_PIXELS = 20_000;

    private static final String TWIN_ZONE_NAME = "3D TWIN SENSOR ZONE (WMS)";
    /** West, south, east, north. */
    private static final double[] TWIN_ZONE = {126.971, 37.561, 126.985, 37.572};

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private final FeatureReader features;
    private final PointDensity density;

    public MapPictureRenderer(FeatureReader features, PointDensity density) {
        this.features = features;
        this.density = density;
    }

    /** @param layer null for every layer */
    byte[] render(MapView view, String layer, boolean transparent) {
        BufferedImage image = new BufferedImage(view.width(), view.height(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g.setFont(LABEL_FONT);
            if (!transparent) {
                g.setColor(BACKGROUND);
                g.fillRect(0, 0, view.width(), view.height());
            }
            view.visible(MARGIN_PIXELS).ifPresent(visible -> {
                drawTwinZone(g, view);
                FeatureReader.Slice few = features.upTo(new FeatureFilter(layer, visible.box()), MAX_SINGLE_FEATURES);
                if (few.more()) {
                    PointDensity.Grid grid = visible.densityGrid();
                    drawDensity(g, view, grid, visible.densityCellPixels(),
                            density.cells(grid, visible.box(), layer, MAX_SINGLE_FEATURES + 1L));
                } else {
                    drawFeatures(g, view, few.rows());
                }
            });
        } finally {
            g.dispose();
        }
        return png(image);
    }

    private static void drawFeatures(Graphics2D g, MapView view, List<FeatureRow> rows) {
        List<double[]> places = rows.stream().map(f -> view.toPixel(f.longitude(), f.latitude())).toList();
        for (int i = 0; i < rows.size(); i++) {
            Color color = colorOf(rows.get(i).layerCode());
            g.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 70));
            g.fill(circle(places.get(i), HALO_RADIUS));
        }
        g.setStroke(new BasicStroke(2f));
        for (int i = 0; i < rows.size(); i++) {
            g.setColor(colorOf(rows.get(i).layerCode()));
            g.fill(circle(places.get(i), SYMBOL_RADIUS));
            g.setColor(BACKGROUND);
            g.draw(circle(places.get(i), SYMBOL_RADIUS));
        }
        if (rows.size() <= MAX_NAMED_FEATURES) {
            drawNames(g, view, rows, places);
        }
    }

    /** Next to its symbol, on the side where it covers no other symbol and no earlier name. Without such a side, no name. */
    private static void drawNames(Graphics2D g, MapView view, List<FeatureRow> rows, List<double[]> places) {
        FontMetrics metrics = g.getFontMetrics();
        List<Rectangle2D> taken = new ArrayList<>();
        places.forEach(place -> taken.add(circle(place, SYMBOL_RADIUS).getBounds2D()));
        for (int i = 0; i < rows.size(); i++) {
            double x = places.get(i)[0];
            double y = places.get(i)[1];
            if (x < 0 || y < 0 || x > view.width() || y > view.height()) {
                continue;
            }
            String name = rows.get(i).name();
            int width = metrics.stringWidth(name) + 8;
            for (double left : new double[]{x + LABEL_GAP, x - LABEL_GAP - width}) {
                Rectangle2D label = new Rectangle2D.Double(left, y - 9, width, LABEL_HEIGHT);
                if (left < 0 || left + width > view.width() || taken.stream().anyMatch(label::intersects)) {
                    continue;
                }
                taken.add(label);
                g.setColor(LABEL_BACKGROUND);
                g.fill(new RoundRectangle2D.Double(left, y - 9, width, LABEL_HEIGHT, 6, 6));
                g.setColor(LABEL_TEXT);
                g.drawString(name, (float) left + 4, (float) y + 3);
                break;
            }
        }
    }

    /** The area of a dot grows with the number of features. The strongest one is the fullest cell of this picture. */
    private static void drawDensity(Graphics2D g, MapView view, PointDensity.Grid grid, double cellPixels,
                                    Collection<PointDensity.Cell> cells) {
        double most = cells.stream().mapToLong(PointDensity.Cell::count).max().orElse(1);
        for (PointDensity.Cell cell : cells) {
            double share = Math.sqrt(cell.count() / most);
            Color color = colorOf(cell.layerCode()).darker();
            g.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), (int) Math.round(110 + 145 * share)));
            g.fill(circle(view.toPixel(grid.lon(cell.x() + 0.5), grid.lat(cell.y() + 0.5)),
                    cellPixels * (0.15 + 0.39 * share)));
        }
    }

    private static void drawTwinZone(Graphics2D g, MapView view) {
        double[] topLeft = view.toPixel(TWIN_ZONE[0], TWIN_ZONE[3]);
        double[] bottomRight = view.toPixel(TWIN_ZONE[2], TWIN_ZONE[1]);
        if (bottomRight[0] - topLeft[0] <= 4 || bottomRight[1] - topLeft[1] <= 4
                || bottomRight[0] < 0 || bottomRight[1] < 0 || topLeft[0] > view.width() || topLeft[1] > view.height()) {
            return;
        }
        double[] topRight = view.toPixel(TWIN_ZONE[2], TWIN_ZONE[3]);
        double[] bottomLeft = view.toPixel(TWIN_ZONE[0], TWIN_ZONE[1]);
        Path2D zone = new Path2D.Double();
        zone.moveTo(topLeft[0], topLeft[1]);
        zone.lineTo(topRight[0], topRight[1]);
        zone.lineTo(bottomRight[0], bottomRight[1]);
        zone.lineTo(bottomLeft[0], bottomLeft[1]);
        zone.closePath();
        g.setColor(new Color(56, 189, 248, 36));
        g.fill(zone);
        if (Math.max(bottomRight[0] - topLeft[0], bottomRight[1] - topLeft[1]) > MAX_OUTLINE_PIXELS) {
            return;
        }
        g.setColor(new Color(56, 189, 248, 180));
        g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 0, new float[]{6f, 4f}, 0));
        g.draw(zone);
        if (g.getFontMetrics().stringWidth(TWIN_ZONE_NAME) + 12 < bottomRight[0] - topLeft[0]) {
            g.drawString(TWIN_ZONE_NAME, (float) topLeft[0] + 6, (float) topLeft[1] + 15);
        }
    }

    private static Ellipse2D circle(double[] middle, double radius) {
        return new Ellipse2D.Double(middle[0] - radius, middle[1] - radius, 2 * radius, 2 * radius);
    }

    private static Color colorOf(String layerCode) {
        return switch (layerCode) {
            case "SENSOR" -> new Color(239, 68, 68);
            case "PARK" -> new Color(52, 211, 153);
            case "TRANSIT" -> new Color(251, 191, 36);
            default -> new Color(56, 189, 248);
        };
    }

    private static byte[] png(BufferedImage image) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", out);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return out.toByteArray();
    }
}
