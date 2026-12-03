package com.example.ai_sql_studio;

import jakarta.servlet.http.HttpSession; // Spring Boot 2.x: use javax.servlet.http.HttpSession
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/sql")
@CrossOrigin(origins = "*")
public class SqlController {

    private static final String API_KEY = System.getenv("GEMINI_API_KEY");

    // Models are tried in order until one answers
    private static final String[] MODELS = {"gemini-3.5-flash-lite", "gemini-3.5-flash"};
    private static final int MAX_ATTEMPTS = 3;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final RestTemplate restTemplate = new RestTemplate();

    // =====================================================================
    //  UPLOAD .SQL FILE
    // =====================================================================
    @PostMapping("/upload-db")
    public ResponseEntity<Map<String, Object>> uploadDb(@RequestParam("file") MultipartFile file) {
        Map<String, Object> response = new HashMap<>();
        if (file.isEmpty()) {
            response.put("error", "Please select a non-empty .sql file.");
            return ResponseEntity.badRequest().body(response);
        }

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().startsWith("--") || line.trim().startsWith("#")) {
                    continue;
                }
                sb.append(line).append("\n");
            }

            int executedCount = 0;
            for (String statement : splitStatements(sb.toString())) {
                try {
                    jdbcTemplate.execute(statement);
                    executedCount++;
                } catch (Exception e) {
                    response.put("error", "Failed at statement #" + (executedCount + 1) + ": "
                            + rootMessage(e) + "  [" + shorten(statement, 150) + "]");
                    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
                }
            }

            response.put("message", "Database script imported successfully! Executed " + executedCount + " statements.");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("error", "Failed to process database script: " + rootMessage(e));
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
        }
    }

    // =====================================================================
    //  RESET DATABASE (delete all tables so you can start completely fresh)
    // =====================================================================
    @PostMapping("/reset-db")
    public ResponseEntity<Map<String, Object>> resetDb() {
        Map<String, Object> res = new HashMap<>();
        try {
            List<String> tables = listTables();
            jdbcTemplate.execute((java.sql.Connection con) -> {
                try (java.sql.Statement st = con.createStatement()) {
                    st.execute("SET FOREIGN_KEY_CHECKS = 0");
                    for (String t : tables) {
                        st.execute("DROP TABLE IF EXISTS `" + t + "`");
                    }
                    st.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
                return null;
            });
            res.put("message", "Deleted " + tables.size() + " tables. The database is now empty.");
            return ResponseEntity.ok(res);
        } catch (Exception e) {
            res.put("error", "Reset failed: " + rootMessage(e));
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(res);
        }
    }

    // =====================================================================
    //  CREATE DATABASE FROM NATURAL LANGUAGE PROMPT
    // =====================================================================
    @PostMapping("/create-db-from-prompt")
    public ResponseEntity<Map<String, Object>> createDbFromPrompt(@RequestBody Map<String, String> request) {
        Map<String, Object> response = new HashMap<>();
        String prompt = request.get("prompt");

        if (prompt == null || prompt.trim().isEmpty()) {
            response.put("error", "Prompt cannot be empty.");
            return ResponseEntity.badRequest().body(response);
        }

        try {
            List<String> executed = new ArrayList<>();
            String lastErr = "";
            boolean success = false;

            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                List<String> tables = listTables();
                String schema = tables.isEmpty() ? "(the database is currently empty)" : getSchemaInfo(tables);

                StringBuilder ai = new StringBuilder();
                ai.append("You are an expert MySQL database architect.\n")
                  .append("CURRENT DATABASE SCHEMA (what already exists):\n").append(schema).append("\n\n")
                  .append("USER REQUEST: \"").append(prompt).append("\"\n\n")
                  .append("RULES:\n")
                  .append("- Generate MySQL statements (CREATE TABLE IF NOT EXISTS, INSERT INTO, ALTER TABLE ... ADD COLUMN) to fulfil the request.\n")
                  .append("- NEVER use DROP, TRUNCATE, DELETE, GRANT or REVOKE.\n")
                  .append("- If a table already exists, do NOT recreate it. Insert using ONLY its existing columns (match the names in the schema above), or add a missing column with ALTER TABLE if really needed.\n")
                  .append("- If the sample rows show that requested data already exists, do NOT insert it again.\n")
                  .append("- Use an INT AUTO_INCREMENT PRIMARY KEY for ids and always list column names explicitly in INSERT statements.\n")
                  .append("- Dates must be in 'YYYY-MM-DD' format. For foreign keys use subqueries like (SELECT id FROM customers WHERE email = '...' LIMIT 1) instead of guessing numeric ids.\n")
                  .append("- Return ONLY valid raw SQL statements separated by semicolons. No markdown, no backticks, no explanations.\n");

                if (attempt > 1) {
                    ai.append("\nA PREVIOUS ATTEMPT FAILED.\n")
                      .append("Statements that already ran successfully (do NOT repeat them):\n")
                      .append(executed.isEmpty() ? "(none)\n" : String.join(";\n", executed) + ";\n")
                      .append("MySQL error: ").append(lastErr).append("\n")
                      .append("Return ONLY the statements that still need to run, with the failed one corrected.\n");
                }

                String script = cleanMarkdown(callGemini(ai.toString()));
                boolean failed = false;

                for (String stmt : splitStatements(script)) {
                    if (stmt.matches("(?is)^\\s*(drop|truncate|grant|revoke|shutdown)\\b.*")) {
                        lastErr = "Blocked unsafe statement: " + shorten(stmt, 100);
                        failed = true;
                        break;
                    }

                    // Skip rows that already exist instead of failing on duplicates
                    String toRun = stmt.replaceFirst("(?i)^\\s*insert\\s+into\\b", "INSERT IGNORE INTO");

                    try {
                        jdbcTemplate.execute(toRun);
                        executed.add(toRun);
                    } catch (Exception e) {
                        lastErr = rootMessage(e) + "  [statement: " + shorten(toRun, 200) + "]";
                        failed = true;
                        break;
                    }
                }

                if (!failed) {
                    success = true;
                    break;
                }
            }

            if (!success) {
                response.put("error", "Could not build the database after " + MAX_ATTEMPTS + " attempts. Last error: " + lastErr
                        + " (Statements that did run: " + executed.size() + ")");
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
            }

            response.put("message", "Database successfully created/updated from prompt! Executed " + executed.size() + " statements.");
            response.put("generatedSql", executed.isEmpty() ? "-- Nothing needed to change." : String.join(";\n", executed) + ";");
            return ResponseEntity.ok(response);

        } catch (Exception e) {
            response.put("error", "Failed to create database from prompt: " + rootMessage(e));
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
        }
    }

    // =====================================================================
    //  NATURAL LANGUAGE QUERY  (flexible + self-correcting)
    // =====================================================================
    @PostMapping("/query")
    public ResponseEntity<Map<String, Object>> processQuery(@RequestBody Map<String, String> request) {
        Map<String, Object> response = new HashMap<>();
        String question = request.get("question");

        if (question == null || question.trim().isEmpty()) {
            response.put("error", "Question prompt cannot be empty.");
            return ResponseEntity.badRequest().body(response);
        }

        try {
            List<String> tables = listTables();
            if (tables.isEmpty()) {
                response.put("error", "No tables found yet. Upload a .sql file or create a database from a prompt first.");
                return ResponseEntity.badRequest().body(response);
            }
            String schema = getSchemaInfo(tables);

            String basePrompt = "You are a MySQL expert who converts plain-English questions into SQL.\n\n"
                    + "DATABASE SCHEMA (with sample rows):\n" + schema + "\n"
                    + "USER QUESTION: \"" + question + "\"\n\n"
                    + "RULES:\n"
                    + "- Be FLEXIBLE with names: the user may write singular or plural (user/users), different letter case, typos, "
                    + "synonyms or partial names. Map every word to the closest REAL table and column in the schema above.\n"
                    + "- Use ONLY tables and columns that exist in the schema, spelled exactly, wrapped in backticks.\n"
                    + "- For text filters use LIKE with wildcards so matching is case-insensitive and forgiving "
                    + "(e.g. WHERE `role` LIKE '%admin%').\n"
                    + "- If the question is vague, make the most reasonable interpretation and answer it. Do not refuse.\n"
                    + "- Return exactly ONE read-only statement (SELECT, SHOW or DESCRIBE).\n"
                    + "- Return ONLY raw JSON, no markdown, no backticks, in this exact shape:\n"
                    + "{\"sql\": \"SELECT ...\", \"explanation\": \"Brief explanation of what the query does\"}";

            String sql = "";
            String explanation = "";
            String lastErr = "";
            List<Map<String, Object>> results = null;
            int attemptsUsed = 0;

            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                attemptsUsed = attempt;
                String prompt = basePrompt;
                if (attempt > 1) {
                    prompt += "\n\nYOUR PREVIOUS ATTEMPT FAILED.\nPrevious SQL: " + sql
                            + "\nMySQL error: " + lastErr
                            + "\nFix it using only real table and column names from the schema. Return the corrected JSON.";
                }

                String cleanText = cleanMarkdown(callGemini(prompt));
                String[] parsed = parseSqlAndExplanation(cleanText);
                sql = parsed[0].trim().replaceAll(";+\\s*$", "");
                explanation = parsed[1];

                if (!isReadOnly(sql)) {
                    lastErr = "Only a single read-only statement (SELECT / SHOW / DESCRIBE) is allowed.";
                    continue;
                }

                try {
                    results = jdbcTemplate.queryForList(sql);
                    break;
                } catch (Exception e) {
                    lastErr = rootMessage(e);
                    results = null;
                }
            }

            if (results == null) {
                response.put("error", "Could not build a working query after " + MAX_ATTEMPTS + " attempts. Last error: " + lastErr);
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
            }

            response.put("sql", sql);
            response.put("explanation", explanation.isEmpty() ? "Executed successfully." : explanation);
            response.put("results", results);
            response.put("attempts", attemptsUsed);
            return ResponseEntity.ok(response);

        } catch (Exception e) {
            response.put("error", "Execution Error: " + rootMessage(e));
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
        }
    }

    // =====================================================================
    //  AUTH (login / logout / guest)
    // =====================================================================
    private final Map<String, String> appUsers = new ConcurrentHashMap<>();

    private String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, String> req, HttpSession session) {
        Map<String, Object> res = new HashMap<>();
        String u = req.getOrDefault("username", "").trim();
        String p = req.getOrDefault("password", "");
        if (u.length() < 3 || p.length() < 4) {
            res.put("error", "Username min 3 chars and password min 4 chars.");
            return ResponseEntity.badRequest().body(res);
        }
        if (appUsers.putIfAbsent(u.toLowerCase(), hash(p)) != null) {
            res.put("error", "Username already exists.");
            return ResponseEntity.status(HttpStatus.CONFLICT).body(res);
        }
        session.setAttribute("user", u);
        session.setAttribute("guest", false);
        res.put("username", u);
        res.put("guest", false);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody Map<String, String> req, HttpSession session) {
        Map<String, Object> res = new HashMap<>();
        String u = req.getOrDefault("username", "").trim();
        String p = req.getOrDefault("password", "");
        String stored = appUsers.get(u.toLowerCase());
        if (stored == null || !stored.equals(hash(p))) {
            res.put("error", "Invalid username or password.");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(res);
        }
        session.setAttribute("user", u);
        session.setAttribute("guest", false);
        res.put("username", u);
        res.put("guest", false);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/guest")
    public ResponseEntity<Map<String, Object>> guest(HttpSession session) {
        session.setAttribute("user", "Guest");
        session.setAttribute("guest", true);
        Map<String, Object> res = new HashMap<>();
        res.put("username", "Guest");
        res.put("guest", true);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpSession session) {
        session.invalidate();
        Map<String, Object> res = new HashMap<>();
        res.put("message", "Logged out successfully");
        return ResponseEntity.ok(res);
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(HttpSession session) {
        Map<String, Object> res = new HashMap<>();
        Object u = session.getAttribute("user");
        res.put("loggedIn", u != null);
        res.put("username", u);
        res.put("guest", Boolean.TRUE.equals(session.getAttribute("guest")));
        return ResponseEntity.ok(res);
    }

    @GetMapping("/history")
    public ResponseEntity<List<Map<String, Object>>> getHistory() {
        return ResponseEntity.ok(new ArrayList<>());
    }

    // =====================================================================
    //  HELPERS
    // =====================================================================

    /** Calls Gemini, trying each model in order. If all fail, reports the error from EVERY model. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private String callGemini(String promptText) throws Exception {
        Map<String, Object> textPart = new HashMap<>();
        textPart.put("text", promptText);

        Map<String, Object> partsMap = new HashMap<>();
        partsMap.put("parts", Collections.singletonList(textPart));

        Map<String, Object> generationConfig = new HashMap<>();
        generationConfig.put("temperature", 0.1);

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("contents", Collections.singletonList(partsMap));
        requestBody.put("generationConfig", generationConfig);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

        StringBuilder allErrors = new StringBuilder();
        for (String model : MODELS) {
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                    + ":generateContent?key=" + GEMINI_API_KEY;
            try {
                ResponseEntity<Map> geminiResponse = restTemplate.postForEntity(url, entity, Map.class);
                String text = extractGeminiText(geminiResponse.getBody());
                if (text != null && !text.trim().isEmpty()) {
                    return text;
                }
                allErrors.append("[").append(model).append(": empty answer] ");
            } catch (HttpClientErrorException | HttpServerErrorException e) {
                allErrors.append("[").append(model).append(" -> Status ").append(e.getStatusCode())
                         .append(": ").append(shorten(e.getResponseBodyAsString(), 300)).append("] ");
            } catch (Exception e) {
                allErrors.append("[").append(model).append(" -> ").append(e.getMessage()).append("] ");
            }
        }
        throw new RuntimeException("Google API Error: " + allErrors);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private String extractGeminiText(Map body) {
        if (body == null || !body.containsKey("candidates")) return "";
        List candidates = (List) body.get("candidates");
        if (candidates == null || candidates.isEmpty()) return "";

        Map firstCandidate = (Map) candidates.get(0);
        Map content = (Map) firstCandidate.get("content");
        if (content == null) return "";
        List parts = (List) content.get("parts");
        if (parts == null || parts.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        for (Object p : parts) {
            Object t = ((Map) p).get("text");
            if (t != null) sb.append(t);
        }
        return sb.toString();
    }

    private String cleanMarkdown(String text) {
        if (text == null) return "";
        String cleaned = text.trim();
        if (cleaned.startsWith("```json")) {
            cleaned = cleaned.substring(7);
        } else if (cleaned.startsWith("```sql")) {
            cleaned = cleaned.substring(6);
        } else if (cleaned.startsWith("```")) {
            cleaned = cleaned.substring(3);
        }
        if (cleaned.endsWith("```")) {
            cleaned = cleaned.substring(0, cleaned.length() - 3);
        }
        return cleaned.trim();
    }

    /** Reads {"sql": "...", "explanation": "..."} without any JSON library. */
    private String[] parseSqlAndExplanation(String text) {
        String sql = extractJsonField(text, "sql");
        String explanation = extractJsonField(text, "explanation");
        if (sql.isEmpty()) sql = text;
        return new String[]{sql, explanation};
    }

    /** Extracts a JSON string value by key, handling escaped quotes and \n. */
    private String extractJsonField(String json, String key) {
        try {
            int keyIndex = json.indexOf("\"" + key + "\"");
            if (keyIndex == -1) return "";
            int colon = json.indexOf(':', keyIndex);
            if (colon == -1) return "";
            int i = json.indexOf('"', colon);
            if (i == -1) return "";

            StringBuilder sb = new StringBuilder();
            for (i = i + 1; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '\\' && i + 1 < json.length()) {
                    char n = json.charAt(++i);
                    switch (n) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'u':
                            if (i + 4 < json.length()) {
                                sb.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                                i += 4;
                            }
                            break;
                        default: sb.append(n);
                    }
                } else if (c == '"') {
                    break;
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isReadOnly(String sql) {
        if (sql == null || sql.isEmpty()) return false;
        String lower = sql.trim().toLowerCase();
        boolean okStart = lower.startsWith("select") || lower.startsWith("with")
                || lower.startsWith("show") || lower.startsWith("describe")
                || lower.startsWith("desc ") || lower.startsWith("explain");
        return okStart && splitStatements(sql).size() == 1;
    }

    /** Splits a script on semicolons, ignoring semicolons inside quotes. */
    private List<String> splitStatements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (quote != 0) {
                cur.append(c);
                if (c == '\\' && quote != '`' && i + 1 < script.length()) {
                    cur.append(script.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                cur.append(c);
            } else if (c == ';') {
                String s = cur.toString().trim();
                if (!s.isEmpty()) out.add(s);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String s = cur.toString().trim();
        if (!s.isEmpty()) out.add(s);
        return out;
    }

    private String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getMessage() != null ? t.getMessage() : String.valueOf(e);
    }

    private String shorten(String s, int max) {
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "...";
    }

    private List<String> listTables() {
        try {
            return jdbcTemplate.queryForList("SHOW TABLES", String.class);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** Schema text for the AI: columns plus up to 3 sample rows per table. */
    private String getSchemaInfo(List<String> tables) {
        StringBuilder sb = new StringBuilder();
        for (String table : tables) {
            sb.append("Table: `").append(table).append("`\nColumns: ");
            try {
                List<Map<String, Object>> cols = jdbcTemplate.queryForList("DESCRIBE `" + table + "`");
                for (Map<String, Object> col : cols) {
                    sb.append(col.get("Field")).append(" (").append(col.get("Type")).append("), ");
                }
            } catch (Exception e) {
                sb.append("(could not read columns)");
            }
            sb.append("\n");
            try {
                List<Map<String, Object>> sample = jdbcTemplate.queryForList("SELECT * FROM `" + table + "` LIMIT 3");
                if (!sample.isEmpty()) {
                    sb.append("Sample rows:\n");
                    for (Map<String, Object> row : sample) {
                        sb.append("  ").append(shorten(row.toString(), 300)).append("\n");
                    }
                }
            } catch (Exception ignored) {
                // sample rows are optional
            }
            sb.append("\n");
        }
        return sb.toString();
    }
}