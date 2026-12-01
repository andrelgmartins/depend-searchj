package br.com.dependsearch;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class Main {
    private static final DateTimeFormatter RUN_ID =
            DateTimeFormatter.ofPattern("uuuu-MM-dd_HH'h'mm'm'ss's'_SSSSSS", Locale.ROOT);
    private static final String HEADER = """
            SET DEFINE OFF
            SET AUTOCOMMIT OFF
            SET SQLBLANKLINES ON
            WHENEVER SQLERROR EXIT FAILURE ROLLBACK
            """;
    private static final String USAGE =
            "Uso: java -jar depend-search-0.1.0.jar --config conexoes.json --root raiz.json [--output pasta]";

    private Main() {}

    public static void main(String[] args) {
        if (args.length == 1 && Set.of("--help", "-h").contains(args[0])) {
            System.out.println(USAGE);
            return;
        }
        try {
            var options = new LinkedHashMap<String, Path>();
            for (int i = 0; i < args.length; i += 2) {
                if (!Set.of("--config", "--root", "--output").contains(args[i]) || i + 1 >= args.length
                        || args[i + 1].startsWith("--")
                        || options.putIfAbsent(args[i], Path.of(args[i + 1])) != null) {
                    throw new IllegalArgumentException(USAGE);
                }
            }
            if (!options.keySet().containsAll(Set.of("--config", "--root"))) {
                throw new IllegalArgumentException(USAGE);
            }
            Config config = Config.read(options.get("--config"), options.get("--output"));
            Config.Root root = Config.readRoot(options.get("--root"), config.source().schema());
            var console = System.console();
            if (console == null) {
                throw new IllegalArgumentException("Execute em um terminal para informar a credencial sem eco.");
            }
            System.out.println("Saída: " + run(config, root, console).toAbsolutePath());
        } catch (Exception error) {
            System.err.println("Erro: " + error.getMessage());
            System.exit(1);
        }
    }

    private static Path run(Config config, Config.Root request, java.io.Console console) throws Exception {
        String stamp = RUN_ID.format(LocalDateTime.now());
        Files.createDirectories(config.output());
        Path staging = Files.createDirectory(config.output().resolve(stamp + ".incompleto"));
        Path logFile = file(staging, "LOG", stamp, "txt");
        Search.Log log = message -> Files.writeString(logFile,
                OffsetDateTime.now().withNano(0) + " " + message + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        try {
            log.line("INICIO");
            Search.Totals totals;
            try (var connection = Oracle.connect(config, config.source(), console, "origem")) {
                Oracle.startSnapshot(connection);
                var search = new Search(connection, config.batchSize(), log);
                var name = new Search.Name(request.schema(), request.table());
                var root = search.table(name, true);
                if (root == null) {
                    throw new IllegalArgumentException("Tabela raiz sem PK visível: " + name.sql() + ".");
                }
                var rootKey = search.root(root, request.values());
                log.line("RAIZ " + name.sql() + " " + json(Search.keyValues(rootKey)));
                try (var csv = new Csv(file(staging, "DEPENDENCIAS", stamp, "csv"));
                     var load = script(file(staging, "INSERTS", stamp, "sql"));
                     var disable = script(file(staging, "DESABILITAR_FKS", stamp, "sql"));
                     var restore = script(file(staging, "RESTAURAR_FKS", stamp, "sql"))) {
                    csv.row("esquema", "tabela", "pk", "colunas_chave", "valores_chave", "fk",
                            "esquema_pai", "tabela_pai", "pk_pai", "colunas_chave_pai", "valores_chave_pai",
                            "profundidade", "sql_select", "sql_insert");
                    totals = search.traversal(root, rootKey, (parent, parentKey, child, childKey, row, fk,
                                                               depth, first) -> {
                        boolean closesOnRoot = child.name().equals(name) && childKey.equals(rootKey);
                        String childValues = json(Search.keyValues(childKey));
                        String insert = "";
                        if (!closesOnRoot) {
                            try {
                                insert = insert(child, row);
                            } catch (InsertUnavailable error) {
                                if (first) {
                                    log.line("INSERT_PENDENTE " + child.name().sql() + " pk=" + childValues
                                            + " motivo=" + error.getMessage());
                                }
                            }
                        }
                        csv.row(child.name().schema(), child.name().table(), child.pk(),
                                json(Search.columnNames(child)), childValues, fk,
                                parent.name().schema(), parent.name().table(), parent.pk(),
                                json(Search.columnNames(parent)), json(Search.keyValues(parentKey)),
                                depth, Search.selectSql(child, childKey), insert);
                        if (first && !insert.isEmpty()) {
                            load.write(insert + "\n\n");
                            return true;
                        }
                        return false;
                    });
                    search.ddl(disable, restore);
                }
            }
            log.line("FIM registros=%d vinculos=%d profundidade_maxima=%d"
                    .formatted(totals.records(), totals.links(), totals.depth()));
            return Files.move(staging, config.output().resolve(stamp));
        } catch (Exception error) {
            try {
                log.line("ERRO " + error.getMessage());
            } catch (IOException logError) {
                error.addSuppressed(logError);
            }
            System.err.println("Execução incompleta: " + staging.toAbsolutePath());
            throw error;
        }
    }

    private static final class InsertUnavailable extends Exception {
        InsertUnavailable(String message) {
            super(message);
        }
    }

    private static String insert(Search.Table child, Object[] row) throws IOException, InsertUnavailable {
        var fields = new ArrayList<SqlScript.Field>();
        for (int i = 0; i < row.length; i++) {
            var column = child.fields().get(i);
            if (column.virtual()) {
                continue;
            }
            String field = child.name().sql() + "." + column.name();
            if (column.generatedAlways()) {
                throw new InsertUnavailable("Não é possível preservar " + field + " com IDENTITY GENERATED ALWAYS.");
            }
            if (!Oracle.SUPPORTED_TYPES.contains(column.type())) {
                if (!column.nullable() && column.defaultLength() == null && column.identity() == null) {
                    throw new InsertUnavailable("Coluna obrigatória sem valor padrão: " + field
                            + " (" + column.type() + ").");
                }
                continue;
            }
            if (row[i] == null && column.defaultOnNull()) {
                throw new InsertUnavailable("INSERT não preservaria NULL em " + field + " com DEFAULT ON NULL.");
            }
            fields.add(new SqlScript.Field(column, row[i]));
        }
        if (fields.isEmpty()) {
            throw new InsertUnavailable("Nenhuma coluna disponível para o INSERT.");
        }
        return SqlScript.insert(child.name().sql(), fields);
    }

    private static Path file(Path directory, String prefix, String stamp, String extension) {
        return directory.resolve(prefix + "__" + stamp + "." + extension);
    }

    private static BufferedWriter script(Path path) throws IOException {
        var writer = Files.newBufferedWriter(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            writer.write(HEADER);
            for (String setting : Oracle.SESSION_SETTINGS) {
                writer.write(setting + ";\n");
            }
            writer.write("\n");
            return writer;
        } catch (IOException error) {
            writer.close();
            throw error;
        }
    }

    private static String json(List<String> values) throws IOException {
        return Config.JSON.writeValueAsString(values);
    }
}
