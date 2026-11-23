// SPDX-License-Identifier: GPL-2.0-or-later
package org.freeplane.plugin.svg;

import java.awt.Font;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.OTFParser;
import org.apache.fontbox.ttf.OS2WindowsMetricsTable;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.fop.apps.io.InternalResourceResolver;
import org.apache.fop.apps.io.ResourceResolverFactory;
import org.apache.fop.fonts.EmbedFontInfo;
import org.apache.fop.fonts.FontAdder;
import org.apache.fop.fonts.FontCacheManagerFactory;
import org.apache.fop.fonts.FontDetectorFactory;
import org.apache.fop.fonts.FontManager;
import org.apache.pdfbox.io.RandomAccessReadBuffer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

final class DynamicSvgFonts {
    private static volatile List<EmbedFontInfo> detectedFonts;
    private static final ConcurrentMap<URI, FaceInfo> knownFaces = new ConcurrentHashMap<>();

    static final class Embedding {
        final JsonArray fontFaces;
        final List<String> warnings;

        Embedding(JsonArray fontFaces, List<String> warnings) {
            this.fontFaces = fontFaces.deepCopy();
            this.warnings = Collections.unmodifiableList(new ArrayList<>(new LinkedHashSet<>(warnings)));
        }
    }

    Embedding embed(Map<Font, String> textByFont, boolean enabled) {
        JsonArray faces = new JsonArray();
        List<String> warnings = new ArrayList<>();
        if (!enabled || textByFont.isEmpty())
            return new Embedding(faces, warnings);
        List<EmbedFontInfo> files;
        try {
            files = detectedFonts();
        } catch (Exception failure) {
            for (Font font : textByFont.keySet())
                warnings.add(description(font) + ": font discovery failed");
            return new Embedding(faces, warnings);
        }
        Set<String> embedded = new HashSet<>();
        for (Map.Entry<Font, String> usage : textByFont.entrySet()) {
            Font font = usage.getKey();
            String reason = embedFace(font, usage.getValue(), files, faces, embedded);
            if (reason != null)
                warnings.add(description(font) + ": " + reason);
        }
        warnings.forEach(s -> System.out.printf("warning: %s%n", s));
        return new Embedding(faces, warnings);
    }

    private static List<EmbedFontInfo> detectedFonts() throws Exception {
        List<EmbedFontInfo> files = detectedFonts;
        if (files == null)
            synchronized (DynamicSvgFonts.class) {
                files = detectedFonts;
                if (files == null) {
                    InternalResourceResolver resolver = ResourceResolverFactory
                            .createDefaultInternalResourceResolver(URI.create("file:/"));
                    FontManager manager = new FontManager(resolver, FontDetectorFactory.createDefault(),
                            FontCacheManagerFactory.createDisabled());
                    List<EmbedFontInfo> detected = new ArrayList<>();
                    manager.autoDetectFonts(true, new FontAdder(manager, resolver, null), false, null, detected);
                    files = Collections.unmodifiableList(detected);
                    detectedFonts = files;
                }
            }
        return files;
    }

    private String embedFace(Font font, String text, List<EmbedFontInfo> files, JsonArray faces, Set<String> embedded) {
        String family = font.getFamily(Locale.ROOT);
        if (family.equalsIgnoreCase(Font.DIALOG) || family.equalsIgnoreCase(Font.DIALOG_INPUT)
                || family.equalsIgnoreCase(Font.SANS_SERIF) || family.equalsIgnoreCase(Font.SERIF)
                || family.equalsIgnoreCase(Font.MONOSPACED))
            return "logical/composite font has no resolved physical face";
        List<EmbedFontInfo> ordered = new ArrayList<>(files);
        ordered.sort(Comparator.comparing((EmbedFontInfo info) -> !isPreferredCandidate(info, font)));
        String reason = "matching physical font file was not found";
        Set<URI> inspected = new HashSet<>();
        URI bestUri = null;
        FaceInfo bestFace = null;
        int bestScore = Integer.MAX_VALUE;
        for (EmbedFontInfo info : ordered) {
            URI uri = info.getEmbedURI();
            if (uri == null || !inspected.add(uri))
                continue;
            if (info.getSubFontName() != null)
                continue;
            FaceInfo face = knownFaces.computeIfAbsent(uri, DynamicSvgFonts::readFaceInfo);
            if (face.failure != null)
                continue;
            boolean byPostScriptName = font.getPSName().equals(face.postScriptName);
            boolean byFamily = family.equalsIgnoreCase(face.family);
            if (font.getPSName().startsWith("Droid") && face.postScriptName.startsWith("Droid")) System.out.printf(":: PSName: %s, family: %s, %s%n", font.getPSName(), family, face);
            if (!byPostScriptName && !byFamily)
                continue;
            if ((face.fsType & OS2WindowsMetricsTable.FSTYPE_RESTRICTED) != 0) {
                reason = "font embedding is restricted";
                continue;
            }
            if ((face.fsType & OS2WindowsMetricsTable.FSTYPE_BITMAP_ONLY) != 0) {
                reason = "font permits bitmap embedding only";
                continue;
            }
            int score = byPostScriptName ? -1 : styleScore(font, face);
            if (score < bestScore) {
                bestScore = score;
                bestUri = uri;
                bestFace = face;
            }
            if (byPostScriptName)
                break;
        }
        if (bestFace == null)
            return reason;
        return embedPhysicalFace(font, text, bestUri, bestFace, family, faces, embedded);
    }

    private int styleScore(Font font, FaceInfo face) {
        int score = Math.abs(face.weight - (font.isBold() ? 700 : 400));
        if (face.italic != font.isItalic())
            score += 1000; // a real italic face beats any upright one
        return score;
    }

    private boolean isPreferredCandidate(EmbedFontInfo info, Font font) {
        String postScriptName = info.getPostScriptName();
        return postScriptName != null && postScriptName.equalsIgnoreCase(font.getPSName());
    }

    private static FaceInfo readFaceInfo(URI uri) {
        if (!"file".equalsIgnoreCase(uri.getScheme()) || uri.getFragment() != null)
            return FaceInfo.failure("font collection or unsupported font location");
        try {
            Path path = Paths.get(uri);
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length < 4 || !isStandalone(bytes))
                return FaceInfo.failure("unsupported font format or font collection");
            boolean openType = bytes[0] == 'O';
            try (RandomAccessReadBuffer input = new RandomAccessReadBuffer(bytes);
                 TrueTypeFont physical = (openType ? new OTFParser() : new TTFParser()).parse(input)) {
                if (physical.getNaming() == null || physical.getOS2Windows() == null)
                    return FaceInfo.failure("physical font has no embedding/style metadata");
                OS2WindowsMetricsTable metrics = physical.getOS2Windows();
                return new FaceInfo(physical.getNaming().getPostScriptName(), physical.getNaming().getFontFamily(),
                        (metrics.getFsSelection() & 1) != 0, metrics.getWeightClass(), metrics.getFsType(), openType);
            }
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            return FaceInfo.failure("font file is inaccessible or cannot be read");
        }
    }

    private String embedPhysicalFace(Font font, String text, URI uri, FaceInfo face, String family, JsonArray faces,
                                     Set<String> embedded) {
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(uri));
            if (bytes.length < 4 || !isStandalone(bytes))
                return "unsupported font format or font collection";
            try (RandomAccessReadBuffer input = new RandomAccessReadBuffer(bytes);
                 TrueTypeFont physical = (face.openType ? new OTFParser() : new TTFParser()).parse(input)) {
                CmapLookup cmap = physical.getUnicodeCmapLookup();
                if (font.canDisplayUpTo(text) >= 0 || cmap == null
                        || text.codePoints().anyMatch(cp -> !Character.isISOControl(cp) && cmap.getGlyphId(cp) == 0))
                    return "text requires unresolved glyph substitution";
                String key = family + "/" + face.italic + "/" + face.weight;
                if (embedded.add(key)) {
                    JsonObject embeddedFace = new JsonObject();
                    embeddedFace.addProperty("family", font.getFamily());
                    embeddedFace.addProperty("style", face.italic ? "italic" : "normal");
                    embeddedFace.addProperty("weight", face.weight);
                    embeddedFace.addProperty("format", face.openType ? "opentype" : "truetype");
                    embeddedFace.addProperty("data", Base64.getEncoder().encodeToString(bytes));
                    faces.add(embeddedFace);
                }
                return null;
            }
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            return "font file is inaccessible or cannot be read";
        }
    }

    private static final class FaceInfo {
        final String postScriptName;
        final String family;
        final boolean italic;
        final int weight;
        final int fsType;
        final boolean openType;
        final String failure;

        FaceInfo(String postScriptName, String family, boolean italic, int weight, int fsType, boolean openType) {
            this.postScriptName = postScriptName;
            this.family = family;
            this.italic = italic;
            this.weight = weight;
            this.fsType = fsType;
            this.openType = openType;
            this.failure = null;
        }

        static FaceInfo failure(String reason) {
            return new FaceInfo(null, null, false, 0, 0, false, reason);
        }

        private FaceInfo(String postScriptName, String family, boolean italic, int weight, int fsType,
                         boolean openType, String failure) {
            this.postScriptName = postScriptName;
            this.family = family;
            this.italic = italic;
            this.weight = weight;
            this.fsType = fsType;
            this.openType = openType;
            this.failure = failure;
        }

        @Override
        public String toString() {
            return String.format("FaceInfo{postScriptName: %s, family: %s, italic: %s, weight: %s, fsType: %s, openType: %s, failure: %s}",
                    postScriptName, family, italic, weight, fsType, openType, failure);
        }
    }

    private static boolean isStandalone(byte[] bytes) {
        return (bytes[0] == 0 && bytes[1] == 1 && bytes[2] == 0 && bytes[3] == 0)
                || (bytes[0] == 'O' && bytes[1] == 'T' && bytes[2] == 'T' && bytes[3] == 'O');
    }

    private String description(Font font) {
        return font.getFamily(Locale.ROOT) + " (" + (font.isBold() ? "bold" : "normal")
                + (font.isItalic() ? ", italic" : "") + ")";
    }
}
