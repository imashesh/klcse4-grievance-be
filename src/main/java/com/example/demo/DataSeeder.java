package com.example.demo;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Seeds the database with all CSE-4 department users on first run.
 * Data is loaded from JSON files in src/main/resources/seed/.
 * Uses a simple manual JSON parser to avoid Jackson dependency.
 */
@Component
public class DataSeeder implements CommandLineRunner {

    @Autowired
    private AppUserRepository userRepo;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired
    private org.springframework.transaction.support.TransactionTemplate transaction;

    @Override
    public void run(String... args) throws Exception {
        transaction.executeWithoutResult(status -> {
            String id = "2500030123";
            int history = jdbc.update("DELETE h FROM grievance_history h JOIN grievances g ON h.grievance_id = g.id WHERE g.student_id = ?", id);
            int grievances = jdbc.update("DELETE FROM grievances WHERE student_id = ?", id);
            int users = jdbc.update("DELETE FROM app_users WHERE login_id = ? AND LOWER(role) = 'student'", id);
            Long remaining = jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM app_users WHERE login_id = ? AND LOWER(role) = 'student') + (SELECT COUNT(*) FROM grievances WHERE student_id = ?)", Long.class, id, id);
            if (remaining == null || remaining != 0) throw new IllegalStateException("Student removal verification failed");
            System.out.println("[StudentRemoval] users=" + users + ", grievances=" + grievances + ", history=" + history + ", remaining=" + remaining);
        });
        boolean empty = userRepo.count() == 0;

        System.out.println("[DataSeeder] Seeding users...");

        // 1. Admin users
        seedFromJson("seed/admin_users.json", empty);

        // 2. Faculty users
        seedFromJson("seed/faculty_users.json", empty);

        // 3. Student users
        seedFromJson("seed/student_users.json", empty);

        System.out.println("[DataSeeder] Done. Total users: " + userRepo.count());
    }

    private void seedFromJson(String path, boolean empty) throws Exception {
        InputStream is = new ClassPathResource(path).getInputStream();
        BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line);
        }
        reader.close();

        List<AppUser> users = parseJsonArray(sb.toString());
        users.removeIf(u -> "2500030123".equals(u.getLoginId()) && "student".equalsIgnoreCase(u.getRole()));
        if (path.endsWith("student_users.json")) {
            transaction.executeWithoutResult(status -> {
                java.util.Map<String, AppUser> existing = new java.util.HashMap<>();
                for (AppUser u : userRepo.findByRole("student")) existing.put(u.getLoginId().trim(), u);
                java.util.Set<String> allowed = new java.util.HashSet<>();
                int added = 0, updated = 0, removed = 0, unavailable = 0;
                for (AppUser source : users) {
                    allowed.add(source.getLoginId());
                    AppUser current = existing.get(source.getLoginId());
                    if (current == null) {
                        if (source.getPassword() == null || source.getPassword().isBlank()) {
                            // No authorized password: create a disabled account with an unguessable credential.
                            source.setPassword(java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID());
                            unavailable++;
                        }
                        userRepo.save(source);
                        added++;
                    } else {
                        current.setName(source.getName());
                        current.setBatch(source.getBatch());
                        current.setFacultyId(source.getFacultyId());
                        userRepo.save(current);
                        updated++;
                    }
                }
                for (AppUser current : existing.values()) {
                    if (!allowed.contains(current.getLoginId().trim())) {
                        userRepo.delete(current);
                        removed++;
                    }
                }
                userRepo.flush();
                if (userRepo.countByRole("student") != allowed.size()) throw new IllegalStateException("Student roster reconciliation failed");
                System.out.println("[RosterSync] students=" + allowed.size() + " added=" + added + " updated=" + updated + " removed=" + removed + " credentialsUnavailable=" + unavailable);
            });
        } else if (empty) userRepo.saveAll(users);
        else if (path.equals("seed/admin_users.json")) {
            // Reconcile only the explicitly registered dual-role account.
            // Preserve existing credentials and all other staff registrations.
            transaction.executeWithoutResult(status -> {
                for (AppUser source : users) {
                    if ("4868".equals(source.getLoginId()) && "admin".equals(source.getRole())
                            && userRepo.findByLoginIdIgnoreCaseAndRole("4868", "deputy_hod").isPresent()
                            && userRepo.findByLoginIdIgnoreCaseAndRole("4868", "admin").isEmpty()) {
                        userRepo.saveAndFlush(source);
                        System.out.println("[RoleReconciliation] Restored registered Admin profile for 4868");
                    }
                }
                System.out.println("[RoleAudit] 4868 admin=" + userRepo.findByLoginIdIgnoreCaseAndRole("4868", "admin").isPresent()
                        + " deputy_hod=" + userRepo.findByLoginIdIgnoreCaseAndRole("4868", "deputy_hod").isPresent());
            });
        }
        long missing = users.stream().filter(u -> userRepo.findByLoginIdIgnoreCaseAndRole(u.getLoginId(), u.getRole()).isEmpty()).count();
        System.out.println("[LoginAudit] " + path + " expected=" + users.size() + " missing=" + missing + " existing=" + (users.size() - missing));
    }

    /**
     * Minimal JSON array-of-objects parser. Expects format:
     * [{"loginId":"...","name":"...","role":"...","password":"...",...}, ...]
     */
    private List<AppUser> parseJsonArray(String json) {
        List<AppUser> users = new ArrayList<>();
        json = json.trim();
        if (!json.startsWith("[") || !json.endsWith("]")) return users;

        // Remove outer brackets
        json = json.substring(1, json.length() - 1).trim();
        if (json.isEmpty()) return users;

        // Split by objects - find matching braces
        List<String> objects = splitObjects(json);

        for (String obj : objects) {
            String loginId = extractField(obj, "loginId");
            String name = extractField(obj, "name");
            String role = extractField(obj, "role");
            String password = extractField(obj, "password");
            String batch = extractField(obj, "batch");
            String facultyId = extractField(obj, "facultyId");
            String categories = extractField(obj, "categories");

            if (loginId != null && name != null && role != null) {
                users.add(new AppUser(loginId, name, role,
                        password,
                        batch, facultyId, categories));
            }
        }

        return users;
    }

    private List<String> splitObjects(String json) {
        List<String> objects = new ArrayList<>();
        int depth = 0;
        int start = -1;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') {
                if (depth == 0) start = i;
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    objects.add(json.substring(start, i + 1));
                    start = -1;
                }
            }
        }
        return objects;
    }

    private String extractField(String obj, String key) {
        String pattern = "\"" + key + "\"";
        int idx = obj.indexOf(pattern);
        if (idx == -1) return null;

        // Find the colon
        int colonIdx = obj.indexOf(':', idx + pattern.length());
        if (colonIdx == -1) return null;

        // Find the value
        int valueStart = colonIdx + 1;
        while (valueStart < obj.length() && obj.charAt(valueStart) == ' ') valueStart++;

        if (valueStart >= obj.length()) return null;

        char first = obj.charAt(valueStart);
        if (first == '"') {
            // String value
            int valueEnd = obj.indexOf('"', valueStart + 1);
            if (valueEnd == -1) return null;
            return obj.substring(valueStart + 1, valueEnd);
        } else if (first == 'n') {
            return null; // null
        } else {
            // Number or other
            int valueEnd = valueStart;
            while (valueEnd < obj.length() && obj.charAt(valueEnd) != ',' && obj.charAt(valueEnd) != '}') {
                valueEnd++;
            }
            return obj.substring(valueStart, valueEnd).trim();
        }
    }
}
