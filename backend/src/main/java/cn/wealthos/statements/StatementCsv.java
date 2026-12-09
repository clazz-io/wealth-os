package cn.wealthos.statements;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class StatementCsv {
    record Row(String externalId, LocalDate bookedOn, String label, String amountFen, String counterAccountId) {}
    record Statement(String provider, String reference, String accountId, LocalDate from, LocalDate to,
                     String openingFen, String closingFen, List<Row> rows) {}
    private static final String HEADER = "external_id,booked_on,label,amount_fen,counter_account_id";
    private static final Pattern FIELD = Pattern.compile("\"((?:[^\"]|\"\")*)\"|([^\",]*)");
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    static Statement parse(String csv) {
        if (csv.length() > 131072) throw error(1, "账单超出 128 Ki 字符");
        var lines = csv.replaceFirst("^\uFEFF", "").lines().toList();
        if (lines.size() < 2 || lines.size() > 502 || !lines.get(1).equals(HEADER)) {
            throw error(2, "模板表头错误或超过 500 笔");
        }
        List<String> meta = columns(lines.getFirst(), 1);
        if (meta.size() != 8 || !meta.getFirst().equals("wealthos-v1")) throw error(1, "模板版本或元数据字段错误");
        for (String code : meta.subList(1, 4)) if (!CODE.matcher(code).matches()) throw error(1, "来源、账单或账户编号无效");
        if (meta.get(1).length() > 32) throw error(1, "来源编号最多 32 个字符");
        LocalDate from = date(meta.get(4), 1);
        LocalDate to = date(meta.get(5), 1);
        if (to.isBefore(from)) throw error(1, "期末早于期初");
        TreeMap<String, Row> rows = new TreeMap<>();
        for (int index = 2; index < lines.size(); index++) {
            int line = index + 1;
            var fields = columns(lines.get(index), line);
            if (fields.size() != 5) throw error(line, "应有五列");
            String id = fields.get(0);
            LocalDate bookedOn = date(fields.get(1), line);
            String label = fields.get(2).strip();
            String counter = fields.get(4);
            long amount = Long.parseLong(fen(fields.get(3), line));
            if (!CODE.matcher(id).matches() || label.isEmpty() || label.length() > 120 || amount == 0 ||
                amount == Long.MIN_VALUE || bookedOn.isBefore(from) || bookedOn.isAfter(to) ||
                (!counter.isEmpty() && !CODE.matcher(counter).matches())) {
                throw error(line, "流水编号、日期、摘要、金额或对方科目无效");
            }
            var row = new Row(id, bookedOn, label, Long.toString(amount), counter.isEmpty() ? null : counter);
            Row previous = rows.putIfAbsent(id, row);
            if (previous != null && !previous.equals(row)) throw error(line, "同一流水编号的内容不一致");
        }
        return new Statement(meta.get(1), meta.get(2), meta.get(3), from, to,
            fen(meta.get(6), 1), fen(meta.get(7), 1), List.copyOf(rows.values()));
    }

    private static List<String> columns(String text, int line) {
        if (text.length() > 2048 || text.indexOf('\0') >= 0) throw error(line, "流水行过长或包含无效字符");
        List<String> fields = new ArrayList<>();
        var field = FIELD.matcher(text);
        int cursor = 0;
        while (true) {
            field.region(cursor, text.length());
            if (!field.lookingAt()) throw error(line, "引号格式无效");
            fields.add(field.group(1) == null ? field.group(2) : field.group(1).replace("\"\"", "\""));
            if (field.end() == text.length()) return fields;
            if (text.charAt(field.end()) != ',') throw error(line, "列分隔符无效");
            cursor = field.end() + 1;
        }
    }

    private static LocalDate date(String value, int line) {
        try {
            if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && !value.startsWith("0000")) return LocalDate.parse(value);
        } catch (DateTimeParseException ignored) {
            // Expose the line number without echoing financial data.
        }
        throw error(line, "日期须为有效的 YYYY-MM-DD");
    }

    private static String fen(String value, int line) {
        try {
            if (value.matches("0|-?[1-9][0-9]{0,18}")) return Long.toString(Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            // Out of bigint range.
        }
        throw error(line, "金额须为带符号的人民币整分");
    }

    static final class Invalid extends RuntimeException {
        Invalid(String message) { super(message); }
    }

    private static Invalid error(int line, String message) {
        return new Invalid("第 " + line + " 行，" + message);
    }
}
