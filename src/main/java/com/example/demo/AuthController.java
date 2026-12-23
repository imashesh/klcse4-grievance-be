package com.example.demo;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    @Autowired
    private AppUserRepository userRepo;

    @Autowired
    private AuthSessions sessions;

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> body) {
        String loginId = body.get("loginId");
        String password = body.get("password");
        if (loginId == null || loginId.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "loginId and password are required."));
        }

        // Authenticate the actual account password; never select a role
        // before validating the credential. ID 4868 is explicitly granted
        // both Deputy HOD and Administrator access when either of its
        // registered accounts authenticates successfully.
        List<AppUser> matches = userRepo.findByLoginIdIgnoreCase(loginId.trim());
        AppUser user = matches.stream()
                .filter(u -> Objects.equals(u.getPassword(), password))
                .filter(u -> "deputy_hod".equalsIgnoreCase(u.getRole()))
                .findFirst()
                .orElseGet(() -> matches.stream()
                        .filter(u -> Objects.equals(u.getPassword(), password))
                        .findFirst().orElse(null));

        if (user == null || ("admin".equalsIgnoreCase(user.getRole()) && !"4868".equals(user.getLoginId()))) {
            return ResponseEntity.status(401)
                    .body(Map.of("error", "Invalid login ID or password."));
        }

        return ResponseEntity.ok(profile(user, sessions.issue(user.getLoginId(), user.getRole())));
    }

    @GetMapping("/me")
    public ResponseEntity<?> me(@RequestHeader(value="Authorization", required=false) String authorization) {
        AuthSessions.Session session = sessions.authenticate(authorization);
        if (session == null) return ResponseEntity.status(401).body(Map.of("error","Session expired. Please sign in again."));
        return userRepo.findByLoginIdIgnoreCaseAndRole(session.loginId(), session.role())
                .<ResponseEntity<?>>map(user -> ResponseEntity.ok(profile(user, authorization.substring(7).trim())))
                .orElseGet(() -> ResponseEntity.status(401).body(Map.of("error","Account no longer available.")));
    }

    private Map<String,Object> profile(AppUser user, String token) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", user.getId());
        response.put("loginId", user.getLoginId());
        response.put("name", user.getName());
        response.put("role", user.getRole());
        response.put("batch", user.getBatch());
        response.put("facultyId", user.getFacultyId());
        response.put("categories", user.getCategories());
        boolean dualRole4868 = "4868".equals(user.getLoginId())
                && ("admin".equalsIgnoreCase(user.getRole())
                    || "deputy_hod".equalsIgnoreCase(user.getRole()))
                && userRepo.findByLoginIdIgnoreCaseAndRole("4868", "admin").isPresent()
                && userRepo.findByLoginIdIgnoreCaseAndRole("4868", "deputy_hod").isPresent();
        response.put("adminAccess", dualRole4868);


        // An authenticated administrator may also use their own Deputy HOD
        // workspace if a separate Deputy HOD account exists for the same ID.
        // This does NOT grant admin privileges to a Deputy HOD login.
        if ("admin".equalsIgnoreCase(user.getRole())) {
            userRepo.findByLoginIdIgnoreCaseAndRole(user.getLoginId(), "deputy_hod")
                    .ifPresent(deputy -> {
                        Map<String, Object> deputyProfile = new LinkedHashMap<>();
                        deputyProfile.put("loginId", deputy.getLoginId());
                        deputyProfile.put("name", deputy.getName());
                        deputyProfile.put("role", deputy.getRole());
                        deputyProfile.put("batch", deputy.getBatch());
                        deputyProfile.put("categories", deputy.getCategories());
                        response.put("deputyHodProfile", deputyProfile);
                    });
        }

        response.put("accessToken", token);
        return response;
    }
    @PostMapping("/logout")
    public ResponseEntity<?> logout(@RequestHeader(value="Authorization", required=false) String authorization) {
        sessions.revoke(authorization);
        return ResponseEntity.noContent().build();
    }
}