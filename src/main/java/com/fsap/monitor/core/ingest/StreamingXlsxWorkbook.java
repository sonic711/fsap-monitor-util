package com.fsap.monitor.core.ingest;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFRichTextString;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTRst;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** 檔案式開啟 XLSX，僅逐列解析選定分頁，不將整份工作表載入記憶體。 */
final class StreamingXlsxWorkbook implements AutoCloseable {

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS");
    private final OPCPackage archive;
    private final XSSFReader reader;
    private final Map<String, String> sheetIds = new LinkedHashMap<>();
    private final Map<Integer, Boolean> dateStyles = new HashMap<>();
    private boolean date1904;
    private boolean tablesLoaded;
    private SharedStrings strings;
    private StylesTable styles;

    static StreamingXlsxWorkbook open(Path file) throws Exception {
        // 不使用 InputStream 開啟 ZIP，避免 POI 先將超過 100MB 的分頁複製成 byte[]。
        OPCPackage archive = OPCPackage.open(file.toFile(), PackageAccess.READ);
        try {
            return new StreamingXlsxWorkbook(archive);
        } catch (Exception failure) {
            try {
                archive.close();
            } catch (Exception closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private StreamingXlsxWorkbook(OPCPackage archive) throws Exception {
        this.archive = archive;
        reader = new XSSFReader(archive);
        try (InputStream metadata = reader.getWorkbookData()) {
            parse(metadata, new DefaultHandler() {
                @Override
                public void startElement(String uri, String localName, String qName, Attributes attributes) {
                    if ("workbookPr".equals(localName)) {
                        date1904 = "1".equals(attributes.getValue("date1904"))
                                || "true".equals(attributes.getValue("date1904"));
                    } else if ("sheet".equals(localName)) {
                        for (int index = 0; index < attributes.getLength(); index++) {
                            if ("id".equals(attributes.getLocalName(index))) {
                                sheetIds.put(attributes.getValue("name"), attributes.getValue(index));
                            }
                        }
                    }
                }
            });
        }
    }

    Set<String> sheetNames() {
        return Collections.unmodifiableSet(sheetIds.keySet());
    }

    void readSheet(String name, RowConsumer consumer) throws Exception {
        if (!sheetIds.containsKey(name)) {
            throw new IllegalArgumentException("Unknown sheet: " + name);
        }
        if (!tablesLoaded) {
            styles = reader.getStylesTable();
            // 注音／讀音標記不是儲存格本文，與原本 XSSFRichTextString 的讀法一致。
            strings = new ReadOnlySharedStringsTable(archive, false);
            tablesLoaded = true;
        }
        try (InputStream sheet = reader.getSheet(sheetIds.get(name))) {
            parse(sheet, new SheetHandler(consumer));
        }
    }

    private static void parse(InputStream source, DefaultHandler handler) throws Exception {
        var parser = XMLHelper.newXMLReader();
        parser.setContentHandler(handler);
        parser.setErrorHandler(handler);
        parser.parse(new InputSource(source));
    }

    private Object number(String raw, int style) {
        double value = Double.parseDouble(raw);
        boolean date = dateStyles.computeIfAbsent(style, key -> {
            if (styles == null) {
                return false;
            }
            var cellStyle = styles.getStyleAt(key);
            return DateUtil.isADateFormat(cellStyle.getDataFormat(), cellStyle.getDataFormatString());
        });
        if (date && DateUtil.isValidExcelDate(value)) {
            var instant = DateUtil.getJavaDate(value, date1904).toInstant();
            LocalDateTime time = LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
            return time.toLocalTime().equals(java.time.LocalTime.MIDNIGHT)
                    ? time.toLocalDate().toString() : time.format(DATE_TIME);
        }
        BigDecimal decimal = BigDecimal.valueOf(value).stripTrailingZeros();
        if (decimal.scale() <= 0) {
            return decimal.longValue();
        }
        return decimal.doubleValue();
    }

    private static String inlineText(String raw) {
        if (!raw.contains("_x")) {
            return raw;
        }
        CTRst text = CTRst.Factory.newInstance();
        text.setT(raw);
        return new XSSFRichTextString(text).getString();
    }

    @Override
    public void close() throws Exception {
        archive.close();
    }

    record CellValue(Object value, String text) { }

    @FunctionalInterface
    interface RowConsumer {
        void accept(List<CellValue> cells) throws Exception;
    }

    private final class SheetHandler extends DefaultHandler {
        private final RowConsumer consumer;
        private List<CellValue> row;
        private int column;
        private int nextColumn;
        private int style;
        private String type;
        private String capture;
        private boolean hasFormula;
        private boolean phonetic;
        private final StringBuilder raw = new StringBuilder();
        private final StringBuilder inline = new StringBuilder();
        private final StringBuilder formula = new StringBuilder();

        private SheetHandler(RowConsumer consumer) {
            this.consumer = consumer;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) {
            switch (localName) {
                case "row" -> {
                    row = new ArrayList<>();
                    nextColumn = 0;
                }
                case "c" -> {
                    String reference = attributes.getValue("r");
                    column = reference == null ? nextColumn : new CellReference(reference).getCol();
                    if (column < 0 || column >= 16384) {
                        throw new IllegalArgumentException("Invalid Excel column: " + reference);
                    }
                    nextColumn = column + 1;
                    type = attributes.getValue("t");
                    String cellStyle = attributes.getValue("s");
                    style = cellStyle == null ? 0 : Integer.parseInt(cellStyle);
                    raw.setLength(0);
                    inline.setLength(0);
                    formula.setLength(0);
                    hasFormula = false;
                    phonetic = false;
                    capture = null;
                }
                case "rPh" -> phonetic = true;
                case "v" -> capture = "value";
                case "f" -> {
                    capture = "formula";
                    hasFormula = true;
                }
                case "t" -> {
                    if ("inlineStr".equals(type) && !phonetic) {
                        capture = "inline";
                    }
                }
                default -> { }
            }
        }

        @Override
        public void characters(char[] buffer, int start, int length) {
            if (capture != null) {
                switch (capture) {
                    case "value" -> raw.append(buffer, start, length);
                    case "formula" -> formula.append(buffer, start, length);
                    case "inline" -> inline.append(buffer, start, length);
                    default -> { }
                }
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) throws SAXException {
            try {
                switch (localName) {
                    case "v", "t", "f" -> capture = null;
                    case "rPh" -> phonetic = false;
                    case "c" -> {
                        while (row.size() <= column) {
                            row.add(null);
                        }
                        row.set(column, cellValue());
                    }
                    case "row" -> consumer.accept(row);
                    default -> { }
                }
            } catch (Exception failure) {
                throw new SAXException("Unable to read worksheet row: " + failure.getMessage(), failure);
            }
        }

        private CellValue cellValue() {
            String value = raw.toString();
            Object normalized;
            String text;
            if ("inlineStr".equals(type) || "s".equals(type) || "str".equals(type)) {
                text = "inlineStr".equals(type) ? inlineText(inline.toString())
                        : "s".equals(type) ? strings.getItemAt(Integer.parseInt(value)).getString() : value;
                normalized = text.isBlank() ? null : text;
            } else if ("b".equals(type)) {
                normalized = "1".equals(value);
                text = Boolean.TRUE.equals(normalized) ? "TRUE" : "FALSE";
            } else if ("e".equals(type)) {
                text = hasFormula ? formula.toString() : value;
                normalized = text.isBlank() ? null : text;
            } else if (!value.isEmpty() || hasFormula) {
                String numeric = value.isEmpty() ? "0" : value;
                if ("d".equals(type)) {
                    numeric = String.valueOf(DateUtil.parseDateTime(numeric));
                }
                normalized = number(numeric, style);
                text = Double.toString(Double.parseDouble(numeric));
            } else {
                normalized = null;
                text = "";
            }
            return new CellValue(normalized, hasFormula ? formula.toString() : text);
        }
    }
}
