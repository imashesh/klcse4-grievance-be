package com.example.demo;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/api/grievances")
public class GrievanceController {

    @Autowired
    private GrievanceRepository grievanceRepo;

    @Autowired
    private AppUserRepository userRepo;
    @Autowired private AuthSessions sessions;
    private AuthSessions.Session session(String header) { return sessions.authenticate(header); }
    private boolean admin(AuthSessions.Session s) {
        return s != null && "4868".equals(s.loginId()) && Set.of("admin","deputy_hod").contains(s.role()) && userRepo.findByLoginIdIgnoreCaseAndRole("4868","admin").isPresent() && userRepo.findByLoginIdIgnoreCaseAndRole("4868","deputy_hod").isPresent();
    }
    private boolean role(AuthSessions.Session s, String role) {
        return s != null && (role.equals(s.role()) || ("deputy_hod".equals(role) && admin(s))) && userRepo.findByLoginIdIgnoreCaseAndRole(s.loginId(),role).isPresent();
    }
    private ResponseEntity<?> denied() { return ResponseEntity.status(403).body(Map.of("error","Access denied.")); }

    @Autowired
    private GrievanceDeletionAuditRepository deletionAuditRepo;

    // Requires a verified production database backup before enabling on Railway.
    @Value("${grievances.admin-deletion.enabled:false}")
    private boolean adminDeletionEnabled;

    // Independent secret: prevents public/default admin credentials from
    // becoming sufficient to authorize an irreversible operation.
    @Value("${grievances.admin-deletion.security-key:}")
    private String adminDeletionSecurityKey;

    // Single-instance counters; seed from both live grievances and permanent deletion
    // audit records so a deleted reference number can never be reissued on restart.
    private final ConcurrentHashMap<String, AtomicInteger> refCounters = new ConcurrentHashMap<>();

    private static final String[] STAGE_ORDER = {"faculty", "coordinator", "deputy_hod", "hod"};

    // ---- Create grievance ----
    @PostMapping
    public ResponseEntity<?> create(@RequestHeader(value="Authorization",required=false) String header, @RequestBody Map<String, Object> body) {
        var s = session(header);
        if (!role(s,"student")) return denied();
        AppUser student = userRepo.findByLoginIdIgnoreCaseAndRole(s.loginId(),"student").orElseThrow();
        String studentLoginId = student.getLoginId();
        String studentName = student.getName();
        String batch = student.getBatch();
        String facultyId = student.getFacultyId();
        String type = (String) body.get("type");
        if (type == null || !Set.of("REG","TT","FDB","INF","EXM","CERT","CRT","GRD").contains(type)) return ResponseEntity.badRequest().body(Map.of("error","Invalid grievance type."));
        String typeLabel = Map.of("REG","Registration Issue","TT","Time Table Issue","FDB","Course Feedback Issue","INF","Classroom/Lab Infrastructure Issue","EXM","Examinations & Evaluation","CERT","Certification Course Issue","CRT","CRT Training Feedback Issue","GRD","Gradesheet Issue").get(type);
        String category = switch(type) { case "INF","GRD" -> "Student Affairs"; case "CRT" -> "Placements"; default -> "Academics"; };
        String description = (String) body.get("description");
        String attachmentName = (String) body.get("attachmentName");
        String attachmentData = (String) body.get("attachmentData");
        if (description == null || description.isBlank()) return ResponseEntity.badRequest().body(Map.of("error","Description is required."));
        if (attachmentData != null && attachmentData.length() > 4200000) return ResponseEntity.badRequest().body(Map.of("error","Attachment exceeds 3 MB."));

        int year = java.time.Year.now().getValue();
        String counterKey = type + "-" + year;
        AtomicInteger counter = refCounters.computeIfAbsent(counterKey, k -> {
            String prefix = "CSE4/" + type + "/" + year + "/";
            int liveMax = grievanceRepo.findAllByOrderByCreatedAtDesc().stream()
                    .map(Grievance::getRefNo)
                    .mapToInt(ref -> referenceSequence(ref, prefix))
                    .max().orElse(0);
            int deletedMax = deletionAuditRepo.findByRefNoStartingWith(prefix).stream()
                    .map(GrievanceDeletionAudit::getRefNo)
                    .mapToInt(ref -> referenceSequence(ref, prefix))
                    .max().orElse(0);
            return new AtomicInteger(Math.max(liveMax, deletedMax));
        });
        int nextNum = counter.incrementAndGet();
        String refNo = String.format("CSE4/%s/%d/%04d", type, year, nextNum);

        String id = "G-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 4);

        Grievance g = new Grievance();
        g.setId(id);
        g.setRefNo(refNo);
        g.setStudentId(studentLoginId);
        g.setStudentName(studentName);
        g.setBatch(batch);
        g.setFacultyId(facultyId);
        g.setType(type);
        g.setTypeLabel(typeLabel);
        g.setCategory(category);
        g.setDescription(description);
        g.setAttachmentName(attachmentName);
        g.setAttachmentData(attachmentData);
        g.setStatus("Pending");
        g.setCurrentStage("faculty");
        g.setCreatedAt(System.currentTimeMillis());

        grievanceRepo.save(g);

        return ResponseEntity.ok(Map.of("refNo", refNo, "id", id));
    }

    // ---- Get grievances for a student ----
    @GetMapping("/student/{studentId}")
    public ResponseEntity<?> getByStudent(@RequestHeader(value="Authorization",required=false) String header, @PathVariable String studentId) {
        var s = session(header);
        if (!role(s,"student") || !s.loginId().equals(studentId)) return denied();
        return ResponseEntity.ok(grievanceRepo.findByStudentIdOrderByCreatedAtDesc(studentId));
    }

    // ---- Get all grievances (admin full register) ----
    @GetMapping
    public ResponseEntity<?> getAll(@RequestHeader(value="Authorization",required=false) String header) {
        if (!admin(session(header))) return denied();
        return ResponseEntity.ok(grievanceRepo.findAllByOrderByCreatedAtDesc());
    }

    // ---- Get grievances for approver queue ----
    @GetMapping("/queue")
    public ResponseEntity<?> getQueue(
            @RequestHeader(value="Authorization",required=false) String header,
            @RequestParam String stage,
            @RequestParam String role,
            @RequestParam String userId,
            @RequestParam(required = false) String batch,
            @RequestParam(required = false) String categories,
            @RequestParam(required = false) String facultyId
    ) {
        var s = session(header);
        if (!Set.of("faculty","coordinator","deputy_hod","hod").contains(role) || !role(s,role) || !s.loginId().equals(userId)) return denied();
        AppUser coordinator = "coordinator".equals(role) ? userRepo.findByLoginIdIgnoreCaseAndRole(userId, "coordinator").orElse(null) : null;
        if ("coordinator".equals(role) && (coordinator == null || coordinator.getBatch() == null || !Set.of("Y23", "Y24", "Y25").contains(coordinator.getBatch()))) return ResponseEntity.status(403).body(Map.of("error", "Invalid coordinator assignment."));
        AppUser deputy = "deputy_hod".equals(role) ? userRepo.findByLoginIdIgnoreCaseAndRole(userId, "deputy_hod").orElse(null) : null;
        if ("deputy_hod".equals(role) && deputy == null) return ResponseEntity.status(403).body(Map.of("error", "Invalid deputy assignment."));
        List<Grievance> all = grievanceRepo.findAllByOrderByCreatedAtDesc();
        List<Grievance> result = new ArrayList<>();

        for (Grievance g : all) {
            boolean inScope = false;
            if ("faculty".equals(role)) {
                inScope = userId.equals(g.getFacultyId());
            } else if ("coordinator".equals(role)) {
                inScope = coordinator.getBatch().equals(g.getBatch()) || Objects.equals(coordinator.getLoginId(), g.getFacultyId());
            } else if ("deputy_hod".equals(role)) {
                inScope = deputyCategory(deputy, g) || Objects.equals(deputy.getLoginId(), g.getFacultyId());
            } else if ("hod".equals(role)) {
                inScope = true;
            }
            if (inScope) result.add(g);
        }

        return ResponseEntity.ok(result);
    }

    // ---- Act on a grievance (approve/reject/resolve) ----
    @Transactional
    @PutMapping("/{id}/action")
    public ResponseEntity<?> act(@RequestHeader(value="Authorization",required=false) String header, @PathVariable String id, @RequestBody Map<String, String> body) {
        var s = session(header);
        if (s == null) return denied();
        Optional<Grievance> opt = grievanceRepo.findByIdForDeletion(id);
        if (opt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        Grievance g = opt.get();
        String action = body.get("action");
        String remarks = body.get("remarks");
        String actorId = body.get("actorId");
        String actorName = body.get("actorName");
        String actorRole = body.get("actorRole");
        if (actorRole == null || !s.loginId().equals(actorId)) return denied();
        boolean ownCounselling = "faculty".equals(actorRole) && (Set.of("coordinator","deputy_hod","hod").contains(s.role()) || admin(s)) && Objects.equals(s.loginId(),g.getFacultyId());
        if (!role(s,actorRole) && !ownCounselling) return denied();

        if (!"Pending".equals(g.getStatus()) || !Objects.equals(actorRole, g.getCurrentStage())) return ResponseEntity.status(409).body(Map.of("error", "Grievance is not awaiting this stage."));
        if (!Set.of("approved", "resolved").contains(action == null ? "" : action) || remarks == null || remarks.isBlank() || ("hod".equals(actorRole) && "approved".equals(action))) return ResponseEntity.badRequest().body(Map.of("error", "Invalid decision or missing remarks."));
        AppUser reviewer = actorId == null ? null : userRepo.findByLoginIdIgnoreCaseAndRole(actorId, actorRole).orElse(null);
        if (reviewer == null && ownCounselling) reviewer = userRepo.findByLoginIdIgnoreCaseAndRole(s.loginId(),s.role()).orElse(null);
        if (reviewer == null || ("faculty".equals(actorRole) && !Objects.equals(reviewer.getLoginId(), g.getFacultyId())) || ("coordinator".equals(actorRole) && !Objects.equals(reviewer.getBatch(), g.getBatch()))) return ResponseEntity.status(403).body(Map.of("error", "Outside reviewer scope."));
        if ("faculty".equals(actorRole) && "approved".equals(action) && userRepo.findByLoginIdIgnoreCaseAndRole(actorId, "hod").isPresent()) return ResponseEntity.badRequest().body(Map.of("error", "HOD may only resolve own counselling grievances."));
        if ("deputy_hod".equals(actorRole) && !deputyCategory(reviewer, g)) return ResponseEntity.status(403).body(Map.of("error", "Outside assigned category."));
        actorName = reviewer.getName();
        GrievanceHistory entry = new GrievanceHistory();
        entry.setGrievance(g);
        entry.setStage(g.getCurrentStage());
        entry.setActorId(actorId);
        entry.setActorName(actorName);
        entry.setActorRole(actorRole);
        entry.setAction(action);
        entry.setRemarks(remarks);
        entry.setTimestamp(System.currentTimeMillis());
        g.getHistory().add(entry);

        if ("rejected".equals(action)) {
            g.setCurrentStage("closed");
            g.setStatus("Rejected");
        } else if ("resolved".equals(action)) {
            g.setCurrentStage("closed");
            g.setStatus("Resolved");
        } else { // approved
            String ns = nextStage(g.getCurrentStage());
            if ("faculty".equals(actorRole)) {
                AppUser coordinator = userRepo.findByLoginIdIgnoreCaseAndRole(actorId, "coordinator").orElse(null);
                if (coordinator != null && Objects.equals(coordinator.getBatch(), g.getBatch())) {
                    GrievanceHistory second = new GrievanceHistory();
                    second.setGrievance(g);
                    second.setStage("coordinator");
                    second.setActorId(actorId);
                    second.setActorName(coordinator.getName());
                    second.setActorRole("coordinator");
                    second.setAction("approved");
                    second.setRemarks(remarks);
                    second.setTimestamp(System.currentTimeMillis());
                    g.getHistory().add(second);
                    ns = "deputy_hod";
                }
            }
            g.setCurrentStage(ns);
            g.setStatus("closed".equals(ns) ? "Resolved" : "Pending");
        }

        grievanceRepo.save(g);

        return ResponseEntity.ok(Map.of("status", g.getStatus(), "currentStage", g.getCurrentStage()));
    }

    /**
     * Intentionally requires fresh server-side admin authentication for every
     * deletion: the existing frontend localStorage role is NOT authentication.
     * Audit insertion and physical deletion are committed atomically.
     */
    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<?> permanentlyDelete(@RequestHeader(value="Authorization",required=false) String header, @PathVariable String id,
                                               @RequestBody Map<String, String> body) {
        if (!admin(session(header))) return denied();
        if (!adminDeletionEnabled || adminDeletionSecurityKey == null
                || adminDeletionSecurityKey.length() < 24) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "Admin deletion is disabled until a backup and deletion security key are configured."));
        }

        String loginId = body.get("adminLoginId");
        String password = body.get("adminPassword");
        String securityKey = body.get("securityKey");
        String confirmedRef = body.get("referenceConfirmation");
        String reason = body.get("reason");
        if (loginId == null || loginId.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Admin credentials are required."));
        }

        if (!"4868".equals(loginId.trim())) return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Admin access restricted."));
        Optional<AppUser> admin = userRepo.findByLoginIdIgnoreCaseAndRole(loginId.trim(), "admin");
        Optional<AppUser> deputy = "4868".equals(loginId.trim())
                ? userRepo.findByLoginIdIgnoreCaseAndRole("4868", "deputy_hod")
                : Optional.empty();

        // Employee 4868 is a designated dual-role user. Re-authenticate with
        // either of their own account passwords, but only if both role
        // registrations exist. Other Deputy HODs receive no Admin access.
        AppUser verifiedActor = null;
        if (admin.isPresent() && MessageDigest.isEqual(
                admin.get().getPassword().getBytes(StandardCharsets.UTF_8),
                password.getBytes(StandardCharsets.UTF_8))) {
            verifiedActor = admin.get();
        } else if ("4868".equals(loginId.trim()) && admin.isPresent() && deputy.isPresent()
                && MessageDigest.isEqual(
                    deputy.get().getPassword().getBytes(StandardCharsets.UTF_8),
                    password.getBytes(StandardCharsets.UTF_8))) {
            verifiedActor = deputy.get();
        }
        if (verifiedActor == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Administrator verification failed."));
        }

        if (securityKey == null || !MessageDigest.isEqual(
                adminDeletionSecurityKey.getBytes(StandardCharsets.UTF_8),
                securityKey.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Deletion security key is incorrect."));
        }

        if (reason == null || reason.trim().length() < 10 || reason.trim().length() > 500) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "A deletion reason of 10 to 500 characters is required."));
        }

        Optional<Grievance> target = grievanceRepo.findByIdForDeletion(id);
        if (target.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Grievance no longer exists."));
        }

        Grievance grievance = target.get();
        if (!"Resolved".equals(grievance.getStatus()) && !"Rejected".equals(grievance.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Only Resolved or Rejected grievances can be deleted."));
        }
        if (!grievance.getRefNo().equals(confirmedRef)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Type the exact grievance reference number to confirm deletion."));
        }

        GrievanceDeletionAudit audit = new GrievanceDeletionAudit();
        audit.setGrievanceId(grievance.getId());
        audit.setRefNo(grievance.getRefNo());
        audit.setOriginalStatus(grievance.getStatus());
        audit.setAdminLoginId(verifiedActor.getLoginId());
        audit.setAdminName(verifiedActor.getName());
        audit.setReason(reason.trim());
        audit.setDeletedAt(System.currentTimeMillis());

        deletionAuditRepo.save(audit);
        grievanceRepo.delete(grievance); // cascades to grievance_history and attachment columns
        return ResponseEntity.ok(Map.of("message", "Grievance permanently deleted.",
                "refNo", grievance.getRefNo()));
    }

    // ---- Stats ----
    @GetMapping("/stats")
    public ResponseEntity<?> stats(@RequestHeader(value="Authorization",required=false) String header) {
        if (!admin(session(header))) return denied();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("total", grievanceRepo.count());
        s.put("pending", grievanceRepo.countByStatus("Pending"));
        s.put("resolved", grievanceRepo.countByStatus("Resolved"));
        s.put("rejected", grievanceRepo.countByStatus("Rejected"));
        return ResponseEntity.ok(s);
    }

    private boolean deputyCategory(AppUser deputy, Grievance g) {
        return deputy != null && deputy.getCategories() != null && g.getCategory() != null && Arrays.stream(deputy.getCategories().split(",")).map(String::trim).anyMatch(c -> c.equalsIgnoreCase(g.getCategory().trim()));
    }

    private String nextStage(String stage) {
        for (int i = 0; i < STAGE_ORDER.length; i++) {
            if (STAGE_ORDER[i].equals(stage)) {
                if (i == STAGE_ORDER.length - 1) return "closed";
                return STAGE_ORDER[i + 1];
            }
        }
        return "closed";
    }

    private static int referenceSequence(String ref, String prefix) {
        if (ref == null || !ref.startsWith(prefix)) return 0;
        try {
            return Integer.parseInt(ref.substring(prefix.length()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
