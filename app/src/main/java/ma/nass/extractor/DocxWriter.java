package ma.nass.extractor;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes a small, valid Word (.docx) file from plain text.
 * Pure Java (no Android classes) so it can be tested on a computer.
 *
 * Each source line becomes its own paragraph, so the Word file keeps the
 * line layout of the original page (handy when proofreading against it).
 * Arabic paragraphs are right-to-left; Latin paragraphs stay left-to-right.
 */
public final class DocxWriter {

    public static final String MIME =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    private static final String FONT_ARABIC = "Noto Naskh Arabic";
    private static final String FONT_LATIN = "Times New Roman";

    private static final String XML_HEAD =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";
    private static final String W_NS =
            "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    private DocxWriter() {
    }

    /**
     * @param pages   text of each page, in order
     * @param markers optional line shown above each page (same size as pages,
     *                entries may be null); pass null for no markers
     */
    public static void write(OutputStream out, List<String> pages, List<String> markers)
            throws IOException {
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "[Content_Types].xml", contentTypes());
        put(zip, "_rels/.rels", rootRels());
        put(zip, "word/_rels/document.xml.rels", documentRels());
        put(zip, "word/styles.xml", styles());
        put(zip, "word/document.xml", document(pages, markers));
        zip.finish();
        zip.flush();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    // ---------------------------------------------------------------- package parts

    private static String contentTypes() {
        return XML_HEAD
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                + "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>"
                + "</Types>";
    }

    private static String rootRels() {
        return XML_HEAD
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                + "</Relationships>";
    }

    private static String documentRels() {
        return XML_HEAD
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                + "</Relationships>";
    }

    private static String styles() {
        return XML_HEAD
                + "<w:styles xmlns:w=\"" + W_NS + "\">"
                + "<w:docDefaults>"
                + "<w:rPrDefault><w:rPr>"
                + "<w:rFonts w:ascii=\"" + FONT_LATIN + "\" w:hAnsi=\"" + FONT_LATIN + "\" w:eastAsia=\"" + FONT_LATIN + "\" w:cs=\"" + FONT_ARABIC + "\"/>"
                + "<w:sz w:val=\"26\"/><w:szCs w:val=\"30\"/>"
                + "<w:lang w:val=\"fr-FR\" w:eastAsia=\"en-US\" w:bidi=\"ar-SA\"/>"
                + "</w:rPr></w:rPrDefault>"
                + "<w:pPrDefault><w:pPr>"
                + "<w:spacing w:after=\"0\" w:line=\"312\" w:lineRule=\"auto\"/>"
                + "<w:jc w:val=\"both\"/>"
                + "</w:pPr></w:pPrDefault>"
                + "</w:docDefaults>"
                + "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\">"
                + "<w:name w:val=\"Normal\"/><w:qFormat/></w:style>"
                + "<w:style w:type=\"paragraph\" w:customStyle=\"1\" w:styleId=\"PageMarker\">"
                + "<w:name w:val=\"Page Marker\"/><w:basedOn w:val=\"Normal\"/>"
                + "<w:pPr><w:spacing w:before=\"0\" w:after=\"160\"/><w:jc w:val=\"center\"/></w:pPr>"
                + "<w:rPr><w:color w:val=\"7F7F7F\"/><w:sz w:val=\"20\"/><w:szCs w:val=\"22\"/></w:rPr>"
                + "</w:style>"
                + "</w:styles>";
    }

    // ---------------------------------------------------------------- body

    private static String document(List<String> pages, List<String> markers) {
        int estimate = 2048;
        for (String p : pages) estimate += (p == null ? 0 : p.length()) * 2 + 200;
        StringBuilder sb = new StringBuilder(estimate);
        sb.append(XML_HEAD).append("<w:document xmlns:w=\"").append(W_NS).append("\"><w:body>");

        for (int i = 0; i < pages.size(); i++) {
            if (i > 0) sb.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>");
            String marker = (markers != null && i < markers.size()) ? markers.get(i) : null;
            if (marker != null && !marker.isEmpty()) paragraph(sb, marker, true);

            String[] lines = normalize(pages.get(i)).split("\n", -1);
            boolean started = false;
            boolean pendingBlank = false;
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty()) {
                    if (started) pendingBlank = true;
                    continue;
                }
                if (pendingBlank) paragraph(sb, "", false);
                pendingBlank = false;
                started = true;
                paragraph(sb, line, false);
            }
            if (!started) paragraph(sb, "", false);
        }

        sb.append("<w:sectPr>")
                .append("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
                .append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/>")
                .append("<w:bidi/>")
                .append("</w:sectPr>")
                .append("</w:body></w:document>");
        return sb.toString();
    }

    /** One paragraph, split into runs so Arabic and Latin words each get the right direction. */
    private static void paragraph(StringBuilder sb, String text, boolean marker) {
        boolean rtl = text.isEmpty() || firstStrongIsRtl(text);
        sb.append("<w:p><w:pPr>");
        if (marker) sb.append("<w:pStyle w:val=\"PageMarker\"/>");
        if (rtl) sb.append("<w:bidi/>");
        sb.append("</w:pPr>");

        int i = 0;
        int n = text.length();
        while (i < n) {
            // Decide the direction of this run from its first strong character.
            boolean runRtl = rtl;
            for (int k = i; k < n; k++) {
                int s = strength(text.charAt(k));
                if (s != 0) {
                    runRtl = s < 0;
                    break;
                }
            }
            int j = i;
            while (j < n) {
                int s = strength(text.charAt(j));
                if (s != 0 && (s < 0) != runRtl) break;
                j++;
            }
            run(sb, text.substring(i, j), runRtl);
            i = j;
        }
        sb.append("</w:p>");
    }

    private static void run(StringBuilder sb, String text, boolean rtl) {
        if (text.isEmpty()) return;
        sb.append("<w:r>");
        if (rtl) sb.append("<w:rPr><w:rtl/></w:rPr>");
        sb.append("<w:t xml:space=\"preserve\">");
        escape(sb, text);
        sb.append("</w:t></w:r>");
    }

    /** -1 for a right-to-left letter, +1 for a left-to-right letter, 0 for neutrals. */
    private static int strength(char c) {
        if (isRtlChar(c)) return -1;
        if (Character.isLetter(c)) return 1;
        return 0;
    }

    static boolean isRtlChar(char c) {
        return (c >= 0x0590 && c <= 0x08FF)
                || (c >= 0xFB1D && c <= 0xFDFF)
                || (c >= 0xFE70 && c <= 0xFEFF);
    }

    private static boolean firstStrongIsRtl(String text) {
        for (int i = 0; i < text.length(); i++) {
            int s = strength(text.charAt(i));
            if (s != 0) return s < 0;
        }
        return true; // numbers/punctuation only: keep the book's default (Arabic) direction
    }

    private static String normalize(String text) {
        if (text == null) return "";
        return text.replace("\r\n", "\n").replace('\r', '\n').replace('\f', '\n');
    }

    /** XML-escapes text and drops characters that are not allowed in XML. */
    private static void escape(StringBuilder sb, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    sb.append(c).append(text.charAt(i + 1));
                    i++;
                }
                continue;
            }
            if (Character.isLowSurrogate(c)) continue;
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\t': sb.append(' '); break;
                default:
                    if (c < 0x20 || c == 0xFFFE || c == 0xFFFF) break;
                    sb.append(c);
            }
        }
    }
}
