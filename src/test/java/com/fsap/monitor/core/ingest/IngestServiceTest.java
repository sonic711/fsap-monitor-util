package com.fsap.monitor.core.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.util.RecordFormatException;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fsap.monitor.core.service.ProjectPathService;
import com.fsap.monitor.infra.config.FsapProperties;

class IngestServiceTest {

    private static final String FILENAME = "FSAP每日交易統計20261219.xlsx";
    @TempDir Path base;
    private final ObjectMapper mapper = new ObjectMapper();

    private IngestService service(String... sheets) {
        var properties = new FsapProperties();
        properties.getPaths().setBaseDir(base.toString());
        properties.getIngest().setTargetSheets(List.of(sheets));
        return new IngestService(new ProjectPathService(properties), properties, mapper);
    }

    private Path input() throws Exception {
        return Files.createDirectories(base.resolve("01_excel_input")).resolve(FILENAME);
    }

    private Path output(String sheet) {
        return base.resolve("02_source_lake/" + sheet + "/" + sheet + "-20261219.jsonl.gz");
    }

    private void workbook(Consumer<XSSFWorkbook> configure) throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            configure.accept(workbook);
            try (var stream = Files.newOutputStream(input())) {
                workbook.write(stream);
            }
        }
    }

    private BufferedReader reader(String sheet) throws Exception {
        return new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(output(sheet))), StandardCharsets.UTF_8));
    }

    private List<JsonNode> rows(String sheet) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        try (var stream = reader(sheet)) {
            for (String line; (line = stream.readLine()) != null;) {
                rows.add(mapper.readTree(line));
            }
        }
        return rows;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesTypedValuesDatesCachedFormulasSparseCellsAndMetadata(boolean date1904) throws Exception {
        workbook(workbook -> {
            workbook.getCTWorkbook().getWorkbookPr().setDate1904(date1904);
            var sheet = workbook.createSheet("MON_LOG");
            var header = sheet.createRow(2);
            String[] names = {"INT", "DEC", "DATE", "TIME", "BOOL", "TEXT", "FORMULA", "ERROR", ""};
            for (int i = 0; i < names.length; i++) header.createCell(i).setCellValue(names[i]);
            var dateStyle = workbook.createCellStyle();
            dateStyle.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd"));
            var timeStyle = workbook.createCellStyle();
            timeStyle.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss.000"));
            var row = sheet.createRow(3);
            row.createCell(0).setCellValue(123);
            row.createCell(1).setCellValue(12.25);
            row.createCell(2).setCellValue(java.time.LocalDateTime.of(2026, 12, 18, 0, 0));
            row.getCell(2).setCellStyle(dateStyle);
            row.createCell(3).setCellValue(java.time.LocalDateTime.of(2026, 12, 18, 10, 11, 12, 123000000));
            row.getCell(3).setCellStyle(timeStyle);
            row.createCell(4).setCellValue(false);
            row.createCell(5).setCellValue("  0007\n中文 _x0041_  ");
            row.createCell(6).setCellFormula("1+2");
            row.createCell(7).setCellErrorValue(FormulaError.DIV0.getCode());
            row.createCell(8).setCellValue("fallback");
            var next = sheet.createRow(5);
            next.createCell(0).setCellValue(0);
            next.createCell(6).setCellFormula("\"cached\"");
            next.createCell(7).setCellFormula("1/0");
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            sheet.createRow(7).createCell(0).setCellStyle(dateStyle);
            sheet.createRow(8).createCell(12).setCellValue("outside headers");
        });
        String legacyText;
        try (var stream = Files.newInputStream(input()); var legacy = WorkbookFactory.create(stream)) {
            legacyText = legacy.getSheet("MON_LOG").getRow(3).getCell(5).getStringCellValue();
        }
        var result = service("MON_LOG").ingest(false, null, "20261219");
        assertThat(result.failures()).isEmpty();
        var rows = rows("MON_LOG");
        assertThat(rows).hasSize(2);
        var row = rows.get(0);
        assertThat(row.get("INT").isIntegralNumber()).isTrue();
        assertThat(row.get("INT").asLong()).isEqualTo(123);
        assertThat(row.get("DEC").asDouble()).isEqualTo(12.25);
        assertThat(row.get("DATE").asText()).isEqualTo("2026-12-18");
        assertThat(row.get("TIME").asText()).isEqualTo("2026-12-18T10:11:12.123000");
        assertThat(row.get("BOOL").isBoolean()).isTrue();
        assertThat(row.get("BOOL").asBoolean()).isFalse();
        // OOXML 的 _x0041_ 會解碼為 A，需與原本 POI 讀取結果一致。
        assertThat(row.get("TEXT").asText()).isEqualTo(legacyText).isEqualTo("  0007\n中文 A  ");
        assertThat(row.get("FORMULA").asInt()).isEqualTo(3);
        assertThat(row.get("ERROR").asText()).isEqualTo("#DIV/0!");
        assertThat(row.get("column_8").asText()).isEqualTo("fallback");
        assertThat(row.get("_file").asText()).isEqualTo(FILENAME);
        assertThat(row.get("_sheet").asText()).isEqualTo("MON_LOG");
        assertThat(row.get("_dt").asText()).isEqualTo("20261219");
        assertThat(row.get("_ingest_ts").asLong()).isPositive();
        assertThat(rows.get(1).get("DEC").isNull()).isTrue();
        assertThat(rows.get(1).get("FORMULA").asText()).isEqualTo("cached");
        assertThat(rows.get(1).get("ERROR").asText()).isEqualTo("1/0");
    }

    @Test
    void preservesInlineTextAndEscapedCharacters() throws Exception {
        String value = "0001 & <中文>\nline\tend";
        try (var workbook = new SXSSFWorkbook(); var stream = Files.newOutputStream(input())) {
            var sheet = workbook.createSheet("MON_LOG");
            sheet.createRow(0).createCell(0).setCellValue("MON_CONTENT");
            sheet.createRow(1).createCell(0).setCellValue(value);
            workbook.write(stream);
        }
        service("MON_LOG").ingest(false, null, null);
        assertThat(rows("MON_LOG").get(0).get("MON_CONTENT").asText()).isEqualTo(value);
    }

    private void simpleWorkbook(String value, boolean addConfig) throws Exception {
        workbook(workbook -> {
            var sheet = workbook.createSheet("MON_LOG");
            sheet.createRow(0).createCell(0).setCellValue("MON_CONTENT");
            sheet.createRow(1).createCell(0).setCellValue(value);
            workbook.createSheet("IGNORED").createRow(0).createCell(0).setCellValue("unused");
            if (addConfig) {
                var config = workbook.createSheet("PR_CFG");
                config.createRow(0).createCell(0).setCellValue("PR_ID");
                config.createRow(1).createCell(0).setCellValue("P1");
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesRichTextWithoutAddingPhoneticAnnotations(boolean inline) throws Exception {
        simpleWorkbook("template", false);
        String rich = "<r><t>監</t></r><r><t>控_x000A_內容</t></r>"
                + "<rPh sb=\"0\" eb=\"2\"><t>phonetic annotation</t></rPh>";
        if (inline) {
            replaceSheet("xl/worksheets/sheet1.xml", stream -> stream.write(
                    ("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
                            + "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>MON_CONTENT</t></is></c></row>"
                            + "<row r=\"2\"><c r=\"A2\" t=\"inlineStr\"><is>" + rich
                            + "</is></c></row></sheetData></worksheet>").getBytes(StandardCharsets.UTF_8)));
        } else {
            replaceSheet("xl/sharedStrings.xml", stream -> stream.write(
                    ("<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"3\" uniqueCount=\"3\">"
                            + "<si><t>MON_CONTENT</t></si><si>" + rich + "</si><si><t>unused</t></si></sst>")
                            .getBytes(StandardCharsets.UTF_8)));
        }
        String legacyText;
        try (var stream = Files.newInputStream(input()); var legacy = WorkbookFactory.create(stream)) {
            legacyText = legacy.getSheet("MON_LOG").getRow(1).getCell(0).getStringCellValue();
        }
        service("MON_LOG").ingest(false, null, null);
        assertThat(rows("MON_LOG").get(0).get("MON_CONTENT").asText()).isEqualTo(legacyText).isEqualTo("監控\n內容");
    }

    @Test
    void supportsIncrementalForceAndNewOptionalSheetsWithoutReadingUnselectedXml() throws Exception {
        var service = service("MON_LOG", "PR_CFG");
        simpleWorkbook("first", false);
        replaceSheet("xl/worksheets/sheet2.xml", stream -> stream.write("not valid XML".getBytes(StandardCharsets.UTF_8)));
        assertThat(service.ingest(false, null, null).writtenFiles()).isEqualTo(1);
        byte[] first = Files.readAllBytes(output("MON_LOG"));
        assertThat(service.ingest(false, null, null).skippedFiles()).isEqualTo(1);
        simpleWorkbook("second", true);
        var incremental = service.ingest(false, null, null);
        assertThat(incremental.writtenFiles()).isEqualTo(1);
        assertThat(Files.readAllBytes(output("MON_LOG"))).isEqualTo(first);
        assertThat(rows("PR_CFG").get(0).get("PR_ID").asText()).isEqualTo("P1");
        assertThat(service.ingest(true, null, null).writtenFiles()).isEqualTo(2);
        assertThat(rows("MON_LOG").get(0).get("MON_CONTENT").asText()).isEqualTo("second");
    }

    @Test
    void malformedSelectedSheetDoesNotReplaceCompletedOutputOrLeavePartialFiles() throws Exception {
        simpleWorkbook("complete", false);
        var service = service("MON_LOG");
        service.ingest(false, null, null);
        byte[] original = Files.readAllBytes(output("MON_LOG"));
        replaceSheet("xl/worksheets/sheet1.xml", stream -> stream.write(
                ("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
                        + "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>MON_CONTENT</t></is></c></row>"
                        + "<row r=\"2\"><c r=\"A2\" t=\"inlineStr\"><is><t>incomplete</t></is></c></row>")
                        .getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> service.ingest(true, null, null)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.readAllBytes(output("MON_LOG"))).isEqualTo(original);
        try (var paths = Files.list(output("MON_LOG").getParent())) {
            assertThat(paths.map(path -> path.getFileName().toString()).toList()).containsExactly("MON_LOG-20261219.jsonl.gz");
        }
    }

    @Test
    void reportsUnreadableWorkbookFilename() throws Exception {
        Files.writeString(input(), "not an XLSX");
        assertThatThrownBy(() -> service("MON_LOG").ingest(false, null, null)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(base.resolve("logs/ingest.log"))).contains("無法讀取 Excel " + FILENAME);
        assertThat(output("MON_LOG")).doesNotExist();
    }

    @Test
    void rejectsDoctypeWithoutPublishingSelectedSheet() throws Exception {
        simpleWorkbook("complete", false);
        replaceSheet("xl/worksheets/sheet1.xml", stream -> stream.write(
                ("<!DOCTYPE worksheet [<!ENTITY secret SYSTEM 'file:///must-not-be-read'>]>"
                        + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData/>"
                        + "</worksheet>").getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> service("MON_LOG").ingest(false, null, null)).isInstanceOf(IllegalStateException.class);
        assertThat(output("MON_LOG")).doesNotExist();
    }

    @Test
    void streamsWorksheetLargerThanLegacyHundredMegabyteLimitWithoutDroppingRows() throws Exception {
        simpleWorkbook("template", false);
        int rowCount = 3400;
        int textLength = 30000;
        replaceSheet("xl/worksheets/sheet1.xml", stream -> {
            stream.write(("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
                    + "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>MON_CONTENT</t></is></c>"
                    + "<c r=\"B1\" t=\"inlineStr\"><is><t>SEQUENCE</t></is></c></row>").getBytes(StandardCharsets.UTF_8));
            for (int index = 0; index < rowCount; index++) {
                String row = "<row r=\"" + (index + 2) + "\"><c r=\"A" + (index + 2)
                        + "\" t=\"inlineStr\"><is><t>" + payload(index, textLength) + "</t></is></c><c r=\"B"
                        + (index + 2) + "\"><v>" + index + "</v></c></row>";
                stream.write(row.getBytes(StandardCharsets.UTF_8));
            }
            stream.write("</sheetData></worksheet>".getBytes(StandardCharsets.UTF_8));
        });
        try (var zip = new ZipFile(input().toFile())) {
            assertThat(zip.getEntry("xl/worksheets/sheet1.xml").getSize()).isGreaterThan(100_000_000);
        }
        assertThatThrownBy(() -> {
            try (var stream = Files.newInputStream(input()); var ignored = WorkbookFactory.create(stream)) { }
        }).isInstanceOf(RecordFormatException.class).hasMessageContaining("100,000,000");
        assertThat(service("MON_LOG").ingest(false, null, null).writtenFiles()).isEqualTo(1);
        try (var reader = reader("MON_LOG")) {
            for (int index = 0; index < rowCount; index++) {
                String line = reader.readLine();
                assertThat(line).isNotNull();
                JsonNode row = mapper.readTree(line);
                assertThat(row.get("MON_CONTENT").asText()).isEqualTo(payload(index, textLength));
                assertThat(row.get("SEQUENCE").asInt()).isEqualTo(index);
            }
            assertThat(reader.readLine()).isNull();
        }
    }

    private static String payload(int index, int length) {
        Random random = new Random(20261219L + index);
        StringBuilder block = new StringBuilder();
        for (int i = 0; i < 1024; i++) block.append((char) ('A' + random.nextInt(26)));
        return block.toString().repeat(length / block.length() + 1).substring(0, length);
    }

    @FunctionalInterface
    private interface EntryWriter { void write(ZipOutputStream stream) throws Exception; }

    private void replaceSheet(String name, EntryWriter writer) throws Exception {
        Path replacement = base.resolve("replacement.xlsx");
        try (var source = new ZipFile(input().toFile()); var target = new ZipOutputStream(Files.newOutputStream(replacement))) {
            var entries = source.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                target.putNextEntry(new ZipEntry(entry.getName()));
                if (name.equals(entry.getName())) {
                    writer.write(target);
                } else {
                    try (var stream = source.getInputStream(entry)) { stream.transferTo(target); }
                }
                target.closeEntry();
            }
        }
        Files.move(replacement, input(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
}
