package org.ipro.utr;

import jakarta.persistence.Tuple;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.ipro.utr.UtrExportService.Column;
import org.ipro.utr.UtrExportService.Format;
import org.ipro.utr.UtrExportService.Request;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class UtrExportWriter {
    private record Reference(Class<?> type, long id) {}

    private final Request report;
    private final List<Tuple> rows;
    private final Map<Reference, String> labels = new HashMap<>();

    UtrExportWriter(Request report, List<Tuple> rows) {
        this.report = report;
        this.rows = rows;
    }

    void write(Format format, OutputStream output) throws IOException {
        if (format == Format.XLSX) writeExcel(output); else writeCsv(output);
    }

    private void writeCsv(OutputStream output) throws IOException {
        var writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        writer.write('\uFEFF');
        csvRow(writer, report.columns().stream().map(Column::title).toList());
        for (Tuple row : rows) {
            csvRow(writer, report.columns().stream().map(column -> display(column, row.get(column.alias()))).toList());
        }
        writer.flush();
    }

    private static void csvRow(BufferedWriter writer, List<?> values) throws IOException {
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) writer.write(',');
            Object value = values.get(index);
            String text = value == null ? "" : value.toString();
            if (value instanceof CharSequence && spreadsheetFormula(text)) text = "'" + text;
            writer.write('"');
            writer.write(text.replace("\"", "\"\""));
            writer.write('"');
        }
        writer.write("\r\n");
    }

    private static boolean spreadsheetFormula(String text) {
        if (text.isEmpty()) return false;
        char first = text.charAt(0);
        if (first == '\t' || first == '\r' || first == '\n') return true;
        String trimmed = text.stripLeading();
        return !trimmed.isEmpty() && "=+-@＝＋－＠".indexOf(trimmed.charAt(0)) >= 0;
    }

    private void writeExcel(OutputStream output) throws IOException {
        if (report.columns().size() + (report.groups().isEmpty() ? 0 : 1) > 16_384) {
            throw new IllegalArgumentException("Слишком много колонок для XLSX");
        }
        try (var book = new SXSSFWorkbook(100)) {
            book.setCompressTempFiles(true);
            new Excel(book).write();
            book.write(output);
        }
    }

    private Object display(Column column, Object value) {
        if (column.referenceType() == null || !(value instanceof Number id)) return value;
        return labels.computeIfAbsent(new Reference(column.referenceType(), id.longValue()),
                key -> report.referenceLabels().apply(key.type(), key.id()));
    }

    private final class Excel {
        private final SXSSFSheet sheet;
        private final CellStyle emphasis;
        private final CellStyle date;
        private final CellStyle dateTime;
        private final boolean grouped = !report.groups().isEmpty();
        private final int dataStart = grouped ? 1 : 0;
        private int next;

        Excel(SXSSFWorkbook book) {
            sheet = book.createSheet("Отчёт");
            sheet.setRowSumsBelow(false);
            sheet.createFreezePane(dataStart, 1);
            emphasis = book.createCellStyle();
            var font = book.createFont();
            font.setBold(true);
            emphasis.setFont(font);
            date = book.createCellStyle();
            date.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd"));
            dateTime = book.createCellStyle();
            dateTime.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss"));
        }

        void write() {
            var header = sheet.createRow(next++);
            if (grouped) {
                writeCell(header.createCell(0), "Группа", emphasis);
                sheet.setColumnWidth(0, 45 * 256);
            }
            for (int i = 0; i < report.columns().size(); i++) {
                String title = report.columns().get(i).title();
                writeCell(header.createCell(i + dataStart), title, emphasis);
                sheet.setColumnWidth(i + dataStart, Math.min(42, Math.max(16, title.length() + 3)) * 256);
            }
            writeLevel(rows, 0);
        }

        private void writeLevel(List<Tuple> items, int depth) {
            if (depth == report.groups().size()) {
                for (Tuple tuple : items) {
                    var row = sheet.createRow(next++);
                    if (depth > 0) sheet.setRowOutlineLevel(row.getRowNum(), depth);
                    for (int i = 0; i < report.columns().size(); i++) {
                        Column column = report.columns().get(i);
                        writeCell(row.createCell(i + dataStart), display(column, tuple.get(column.alias())), null);
                    }
                }
                return;
            }
            Column level = report.groups().get(depth);
            var groups = new LinkedHashMap<Object, List<Tuple>>();
            for (Tuple row : items) {
                groups.computeIfAbsent(row.get(level.alias()), key -> new ArrayList<>()).add(row);
            }
            groups.forEach((key, members) -> {
                var header = sheet.createRow(next++);
                if (depth > 0) sheet.setRowOutlineLevel(header.getRowNum(), depth);
                Object label = display(level, key);
                writeCell(header.createCell(0), level.title() + ": " + (label == null ? "—" : label)
                        + " (" + members.size() + ")", emphasis);
                for (int i = 0; i < report.columns().size(); i++) {
                    Column column = report.columns().get(i);
                    var aggregation = report.aggregates().stream()
                            .filter(item -> item.fieldPath().equals(column.alias())).findFirst();
                    if (aggregation.isPresent()) {
                        writeCell(header.createCell(i + dataStart), aggregate(members, aggregation.get()), emphasis);
                    }
                }
                writeLevel(members, depth + 1);
            });
        }

        private void writeCell(Cell cell, Object value, CellStyle style) {
            if (style != null) cell.setCellStyle(style);
            if (value == null) return;
            if (value instanceof Boolean bool) {
                cell.setCellValue(bool);
            } else if (value instanceof Number number && numeric(number)) {
                cell.setCellValue(number.doubleValue());
            } else if (value instanceof LocalDate time && time.getYear() >= 1900 && time.getYear() <= 9999) {
                cell.setCellValue(time);
                cell.setCellStyle(date);
            } else if (value instanceof LocalDateTime time && time.getYear() >= 1900 && time.getYear() <= 9999) {
                cell.setCellValue(time);
                cell.setCellStyle(dateTime);
            } else {
                String text = value.toString();
                cell.setCellValue(text.length() > 32767 ? text.substring(0, 32767) : text);
            }
        }
    }

    private static boolean numeric(Number value) {
        // Excel stores up to 15 significant digits. Keep exact long identifiers and decimals as text.
        return Double.isFinite(value.doubleValue()) && decimal(value).stripTrailingZeros().precision() <= 15;
    }

    private static BigDecimal decimal(Number value) {
        return value instanceof BigDecimal exact ? exact : new BigDecimal(value.toString());
    }

    private static BigDecimal aggregate(List<Tuple> rows, org.ipro.filtergrid.grouping.GroupAggregation aggregation) {
        BigDecimal result = null;
        int count = 0;
        for (Tuple row : rows) {
            if (!(row.get(aggregation.fieldPath()) instanceof Number number) || !Double.isFinite(number.doubleValue())) continue;
            BigDecimal value = decimal(number);
            count++;
            if (result == null) result = value;
            else result = switch (aggregation.function()) {
                case SUM, AVG -> result.add(value);
                case MIN -> result.min(value);
                case MAX -> result.max(value);
            };
        }
        if (aggregation.function() == org.ipro.filtergrid.grouping.GroupAggregation.AggFunction.AVG && count > 0) {
            return result.divide(BigDecimal.valueOf(count), MathContext.DECIMAL64);
        }
        return result;
    }
}
