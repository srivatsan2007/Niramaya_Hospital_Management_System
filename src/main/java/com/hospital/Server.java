package com.hospital;

import com.hospital.dao.*;
import com.hospital.model.*;
import com.hospital.service.*;
import com.hospital.security.PasswordUtil;
import com.hospital.security.RateLimiter;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.security.SecureRandom;

/**
 * Niramaya Smart Hospital — Full Backend Server.
 * Supports static web assets serving and JDBC REST APIs for:
 * - Dynamic Doctor Availability System
 * - Doctor Registration & Role-based Login
 * - Patient Appointment Booking
 * - Clinical Prescriptions Engine
 * - Laboratory Module & Lab Reports
 * - Automatic Pharmacy Workflow & Inventory Management
 * - Advanced Telemedicine & Online Consultation Module
 */
public class Server {

    private static final int PORT = System.getenv("PORT") != null ? Integer.parseInt(System.getenv("PORT")) : 8080;
    private static final Path PUBLIC_DIR = Paths.get("public").toAbsolutePath().normalize();
    private static final Path REPORTS_DIR = Paths.get("Reports").toAbsolutePath().normalize();

    private static final PharmacyStaffDAO pharmacyStaffDAO = new PharmacyStaffDAO();
    private static final LabTechnicianDAO labTechnicianDAO = new LabTechnicianDAO();
    private static final DoctorDAO doctorDAO = new DoctorDAO();
    private static final AppointmentDAO appointmentDAO = new AppointmentDAO();
    private static final PrescriptionDAO prescriptionDAO = new PrescriptionDAO();
    private static final PatientDAO patientDAO = new PatientDAO();
    private static final LabBookingDAO labBookingDAO = new LabBookingDAO();
    private static final LabPaymentDAO labPaymentDAO = new LabPaymentDAO();
    private static final LabReportDAO labReportDAO = new LabReportDAO();
    private static final PharmacyOrderDAO pharmacyOrderDAO = new PharmacyOrderDAO();
    private static final MedicineDAO medicineDAO = new MedicineDAO();
    private static final AdminDAO adminDAO = new AdminDAO();
    private static final StaffDAO staffDAO = new StaffDAO();
    private static final NurseDAO nurseDAO = new NurseDAO();
    private static final ActivityLogDAO activityLogDAO = new ActivityLogDAO();
    private static final NotificationManager notificationManager = new NotificationManager();
    private static final DatabaseManagerDAO databaseManagerDAO = new DatabaseManagerDAO();
    private static final OnlineConsultationDAO onlineConsultationDAO = new OnlineConsultationDAO();
    private static final DailyReportDAO dailyReportDAO = new DailyReportDAO();
    private static final ContactDAO contactDAO = new ContactDAO();
    private static final OperationReportDAO operationReportDAO = new OperationReportDAO();
    private static final BirthReportDAO birthReportDAO = new BirthReportDAO();
    private static final IpdDAO ipdDAO = new IpdDAO();
    private static final LoginSecurityDAO loginSecurityDAO = new LoginSecurityDAO();
    private static final FollowUpDAO followUpDAO = new FollowUpDAO();

    public static String hashPassword(String rawPassword) {
        return PasswordUtil.hash(rawPassword);
    }

    // =========================================================
    // SERVER-SIDE SESSION STORE & ROLE CHECKS
    // =========================================================
    private static final class SessionInfo {
        final String email, role, name, userId;
        SessionInfo(String email, String role, String name, String userId) {
            this.email = email; this.role = role; this.name = name; this.userId = userId;
        }
    }

    private static final Map<String, SessionInfo> SESSIONS = new ConcurrentHashMap<>();
    private static final SecureRandom SESSION_RANDOM = new SecureRandom();
    private static final SecureRandom OTP_RANDOM = new SecureRandom();

    private static String generateSixDigitOtp() {
        return String.format("%06d", OTP_RANDOM.nextInt(1_000_000));
    }

    private static void invalidateSessionsForEmail(String email) {
        if (email == null || email.trim().isEmpty()) return;
        String target = email.trim();
        SESSIONS.entrySet().removeIf(e -> e.getValue() != null && e.getValue().email != null
                && e.getValue().email.equalsIgnoreCase(target));
    }
    // Each portal role has its own session cookie, so a login on one dashboard
    // (for example patient or doctor) does not replace a nurse or admin session.
    private static final String SESSION_COOKIE_PREFIX = "NIRAMAYA_SESSION_";
    private static final String[] SESSION_ROLE_KEYS = {
        "patient", "doctor", "nurse", "admin", "pharmacy", "technician", "receptionist"
    };
    private static final long SESSION_TTL_SECONDS = 8L * 60 * 60;

    private static String createSession(String email, String role, String name, String userId) {
        byte[] raw = new byte[32];
        SESSION_RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        SESSIONS.put(token, new SessionInfo(email, role, name, userId));
        return token;
    }

    private static String sessionCookieNameForRole(String role) {
        String r = normalizeRoleName(role);
        if (r.equals("administrator")) r = "admin";
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < r.length(); i++) {
            char c = r.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) safe.append(c);
        }
        if (safe.length() == 0) safe.append("staff");
        return SESSION_COOKIE_PREFIX + safe.toString().toUpperCase(Locale.ROOT);
    }

    private static String sessionCookie(String token, String role) {
        return sessionCookieNameForRole(role) + "=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + SESSION_TTL_SECONDS;
    }

    private static String expiredSessionCookie(String cookieName) {
        return cookieName + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0";
    }

    private static String cookieToken(HttpExchange exchange, String cookieName) {
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies != null) {
            for (String header : cookies) {
                for (String part : header.split(";")) {
                    String p = part.trim();
                    if (p.startsWith(cookieName + "=")) {
                        return p.substring(cookieName.length() + 1).trim();
                    }
                }
            }
        }
        return null;
    }

    private static String bearerTokenFromRequest(HttpExchange exchange) {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        return null;
    }

    private static SessionInfo sessionFromCookie(HttpExchange exchange, String cookieName) {
        String token = cookieToken(exchange, cookieName);
        if (token == null || token.isEmpty()) return null;
        return SESSIONS.get(token);
    }

    private static String normalizedRoleHint(String raw) {
        return normalizeRoleName(raw == null ? "" : raw);
    }

    private static String portalHintForPath(String path) {
        String p = path == null ? "" : path;
        if (p.equals("/dashboard.html") || p.startsWith("/patient/") || p.startsWith("/api/patient/")) return "patient";
        if (p.equals("/doctor-dashboard.html") || p.startsWith("/api/doctor/")) return "doctor";
        if (p.equals("/nurse-dashboard.html") || p.startsWith("/api/nurse/")) return "nurse";
        if (p.equals("/admin-dashboard.html") || p.equals("/admin.html") || p.startsWith("/api/admin/")) return "admin";
        if (p.equals("/pharmacy-dashboard.html")) return "pharmacy";
        if (p.equals("/lab-dashboard.html")) return "technician";
        if (p.equals("/receptionist-dashboard.html") || p.startsWith("/api/receptionist/")) return "receptionist";
        return "";
    }

    // The browser sends its role in X-Niramaya-Portal, so each tab uses its own role
    // cookie. Without the header (page loads, direct calls) the path decides.
    private static String sessionPortalHint(HttpExchange exchange) {
        String fromHeader = normalizedRoleHint(exchange.getRequestHeaders().getFirst("X-Niramaya-Portal"));
        if (!fromHeader.isEmpty()) return fromHeader;
        if (exchange.getRequestURI() != null) return portalHintForPath(exchange.getRequestURI().getPath());
        return "";
    }

    private static SessionInfo sessionForRoleCookie(HttpExchange exchange, String roleKey) {
        SessionInfo s = sessionFromCookie(exchange, sessionCookieNameForRole(roleKey));
        if (s == null) return null;
        if (normalizeRoleName(s.role).equals(normalizeRoleName(roleKey))) return s;
        return null;
    }

    private static SessionInfo getSession(HttpExchange exchange) {
        String bearer = bearerTokenFromRequest(exchange);
        if (bearer != null && !bearer.isEmpty()) {
            SessionInfo bearerSession = SESSIONS.get(bearer);
            if (bearerSession != null) return bearerSession;
        }
        String roleKey = sessionPortalHint(exchange);
        if (!roleKey.isEmpty()) {
            return sessionForRoleCookie(exchange, roleKey);
        }
        // No role hint: accept the first valid role cookie on this browser.
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies != null) {
            for (String header : cookies) {
                for (String part : header.split(";")) {
                    String p = part.trim();
                    int eq = p.indexOf('=');
                    if (eq <= 0) continue;
                    String name = p.substring(0, eq);
                    if (!name.startsWith(SESSION_COOKIE_PREFIX)) continue;
                    String token = p.substring(eq + 1).trim();
                    if (token.isEmpty()) continue;
                    SessionInfo s = SESSIONS.get(token);
                    if (s != null) return s;
                }
            }
        }
        return null;
    }

    private static void removeSession(HttpExchange exchange) {
        String roleKey = sessionPortalHint(exchange);
        if (!roleKey.isEmpty()) {
            String cookieName = sessionCookieNameForRole(roleKey);
            String token = cookieToken(exchange, cookieName);
            if (token != null && !token.isEmpty()) SESSIONS.remove(token);
            exchange.getResponseHeaders().add("Set-Cookie", expiredSessionCookie(cookieName));
            return;
        }
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies != null) {
            for (String header : cookies) {
                for (String part : header.split(";")) {
                    String p = part.trim();
                    int eq = p.indexOf('=');
                    if (eq <= 0) continue;
                    String name = p.substring(0, eq);
                    if (!name.startsWith(SESSION_COOKIE_PREFIX)) continue;
                    String token = p.substring(eq + 1).trim();
                    if (!token.isEmpty()) SESSIONS.remove(token);
                    exchange.getResponseHeaders().add("Set-Cookie", expiredSessionCookie(name));
                }
            }
        }
        for (String key : SESSION_ROLE_KEYS) {
            exchange.getResponseHeaders().add("Set-Cookie", expiredSessionCookie(sessionCookieNameForRole(key)));
        }
    }

    private static boolean isPublicApiPath(String path, String method) {
        if (path.equals("/api/doctors") || path.startsWith("/api/doctors/")) {
            return "GET".equalsIgnoreCase(method);
        }
        switch (path) {
            case "/api/health":
            case "/api/login":
            case "/api/logout":
            case "/api/login-status":
            case "/api/register":
            case "/api/send-otp":
            case "/api/forgot-password":
            case "/api/reset-password":
            case "/api/contact/submit":
            case "/api/public/settings":
                return true;
            default:
                return false;
        }
    }

    private static String normalizeRoleName(String raw) {
        String r = raw == null ? "" : raw.toLowerCase().trim();
        if (r.equals("administrator")) return "admin";
        if (r.equals("pharmacist") || r.equals("pharmacy staff")) return "pharmacy";
        if (r.equals("lab_tech") || r.equals("lab technician") || r.equals("lab")) return "technician";
        if (r.equals("reception")) return "receptionist";
        return r;
    }

    private static boolean isStaffPortalRole(String normalizedRole) {
        switch (normalizedRole) {
            case "admin":
            case "doctor":
            case "nurse":
            case "technician":
            case "pharmacy":
            case "receptionist":
                return true;
            default:
                return false;
        }
    }

    private static String dashboardPathForRole(String rawRole) {
        switch (normalizeRoleName(rawRole)) {
            case "admin": return "/admin-dashboard.html";
            case "doctor": return "/doctor-dashboard.html";
            case "nurse": return "/nurse-dashboard.html";
            case "pharmacy": return "/pharmacy-dashboard.html";
            case "technician": return "/lab-dashboard.html";
            case "receptionist": return "/receptionist-dashboard.html";
            case "patient": return "/dashboard.html";
            default: return null;
        }
    }

    private static List<String> protectedPageRoles(String servedName) {
        switch (servedName) {
            case "dashboard.html": return Arrays.asList("patient");
            case "admin-dashboard.html":
            case "admin.html": return Arrays.asList("admin");
            case "doctor-dashboard.html": return Arrays.asList("doctor");
            case "nurse-dashboard.html": return Arrays.asList("nurse");
            case "pharmacy-dashboard.html": return Arrays.asList("pharmacy");
            case "lab-dashboard.html": return Arrays.asList("technician");
            case "receptionist-dashboard.html": return Arrays.asList("receptionist");
            case "telemedicine.html": return Arrays.asList("doctor", "patient");
            default: return null;
        }
    }

    private static void sendRedirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private static boolean roleIn(String role, String... allowed) {
        for (String a : allowed) {
            if (a.equals(role)) return true;
        }
        return false;
    }

    private static boolean isPatient(SessionInfo s) {
        return s != null && "patient".equals(normalizeRoleName(s.role));
    }

    private static String ownPatientId(SessionInfo s) {
        return s != null && s.userId != null ? s.userId.trim() : "";
    }

    private static boolean appointmentBelongsToPatient(String appointmentId, String patientId) {
        if (appointmentId == null || appointmentId.trim().isEmpty() || patientId == null || patientId.trim().isEmpty()) return false;
        String id = appointmentId.trim();
        String plain = id.startsWith("#") ? id.substring(1) : id;
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT 1 FROM appointments WHERE (appointment_id = ? OR appointment_id = ?) AND LOWER(patient_id) = LOWER(?) LIMIT 1")) {
            ps.setString(1, id);
            ps.setString(2, plain);
            ps.setString(3, patientId.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean consultationAssignedToSession(OnlineConsultation c, SessionInfo s) {
        if (c == null || s == null) return false;
        String role = normalizeRoleName(s.role);
        String uid = s.userId == null ? "" : s.userId.trim();
        if (uid.isEmpty()) return false;
        if ("patient".equals(role)) return uid.equalsIgnoreCase(c.getPatientId());
        if ("doctor".equals(role)) return uid.equalsIgnoreCase(c.getDoctorId());
        return false;
    }

    private static boolean doctorHasPatient(SessionInfo s, String patientId) {
        if (s == null || patientId == null || patientId.trim().isEmpty()) return false;
        String doctorId = s.userId == null ? "" : s.userId.trim();
        if (doctorId.isEmpty()) return false;
        try (Connection conn = DBConnection.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM appointments WHERE LOWER(patient_id) = LOWER(?) AND LOWER(doctor_id) = LOWER(?) LIMIT 1")) {
                ps.setString(1, patientId.trim());
                ps.setString(2, doctorId);
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return true; }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM online_consultation WHERE LOWER(patient_id) = LOWER(?) AND LOWER(doctor_id) = LOWER(?) LIMIT 1")) {
                ps.setString(1, patientId.trim());
                ps.setString(2, doctorId);
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return true; }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean roleAllowed(String path, String method, String rawRole) {
        String r = normalizeRoleName(rawRole);
        String m = method == null ? "" : method.toUpperCase(Locale.ROOT);
        if (r.isEmpty()) return false;

        // Public auth utility routes that need a valid session but no specific role.
        if (path.equals("/api/dashboard-stats") || path.equals("/api/auth/session")
                || path.equals("/api/account/settings") || path.equals("/api/hospital/settings")) {
            return isStaffPortalRole(r) || r.equals("patient");
        }
        if (path.equals("/api/activity-logs")) return "GET".equals(m) ? r.equals("admin") : (isStaffPortalRole(r) || r.equals("patient"));
        if (path.equals("/api/user-timestamps")) return r.equals("admin");
        if (path.equals("/api/staff/profile")) return roleIn(r, "doctor", "nurse", "pharmacy", "technician", "admin");

        // Appointments and prescriptions.
        if (path.equals("/api/appointments")) return roleIn(r, "patient", "doctor", "nurse", "receptionist", "admin");
        if (path.equals("/api/appointment/approve")) return roleIn(r, "doctor", "admin");
        if (path.equals("/api/appointment/cancel")) return roleIn(r, "patient", "doctor", "admin", "receptionist");
        if (path.equals("/api/appointment/status")) return roleIn(r, "doctor", "admin", "receptionist");
        if (path.equals("/api/prescriptions")) {
            if ("POST".equals(m)) return roleIn(r, "doctor", "admin");
            return roleIn(r, "patient", "doctor", "nurse", "pharmacy", "admin");
        }
        if (path.equals("/api/doctor/prescribe")) return "POST".equals(m) && roleIn(r, "doctor", "admin");
        if (path.equals("/api/patients")) return roleIn(r, "doctor", "nurse", "receptionist", "pharmacy", "technician", "admin");
        if (path.equals("/api/nurses")) return "GET".equals(m) && roleIn(r, "doctor", "nurse", "receptionist", "admin");

        // Patient portal APIs always use the signed-in patient's own ID.
        if (path.startsWith("/api/patient/")) return r.equals("patient");

        // Doctor routes.
        if (path.startsWith("/api/doctor/")) {
            if (path.equals("/api/doctor/availability")) return roleIn(r, "patient", "doctor", "nurse", "receptionist", "admin");
            if (path.equals("/api/doctor/toggle-availability") || path.equals("/api/doctor/update") || path.equals("/api/doctor/delete")) return roleIn(r, "doctor", "admin");
            if (path.equals("/api/doctor/patient-vitals")) return roleIn(r, "doctor", "nurse", "admin");
            if (path.equals("/api/doctor/todays-patients") || path.equals("/api/doctor/completed-consultations") || path.equals("/api/doctor/complete-consultation")) return roleIn(r, "doctor", "admin");
            return false;
        }

        // Nurse routes.
        if (path.startsWith("/api/nurse/")) return roleIn(r, "nurse", "admin");

        // Laboratory routes.
        if (path.equals("/api/lab/bookings")) return roleIn(r, "patient", "doctor", "technician", "receptionist", "admin");
        if (path.equals("/api/lab/payments") || path.equals("/api/lab/pay")) return roleIn(r, "patient", "technician", "admin");
        if (path.equals("/api/lab/reports")) {
            if ("POST".equals(m)) return roleIn(r, "technician", "admin");
            return roleIn(r, "patient", "doctor", "technician", "admin");
        }
        if (path.equals("/api/lab/pos-booking") || path.equals("/api/lab/complete-test")) return roleIn(r, "technician", "admin");
        if (path.equals("/api/lab/todays-orders")) return roleIn(r, "technician", "admin");
        if (path.equals("/api/lab/completed-reports")) return roleIn(r, "patient", "technician", "admin");

        // Pharmacy routes.
        if (path.equals("/api/pharmacy/orders")) return "POST".equals(m) ? roleIn(r, "patient", "pharmacy", "admin") : roleIn(r, "patient", "doctor", "pharmacy", "admin");
        if (path.equals("/api/pharmacy/order-items") || path.equals("/api/pharmacy/invoice")) return roleIn(r, "patient", "doctor", "pharmacy", "admin");
        if (path.equals("/api/pharmacy/pay")) return roleIn(r, "patient", "pharmacy", "admin");
        if (path.equals("/api/pharmacy/medicines") || path.equals("/api/pharmacy/available-medicines")) return roleIn(r, "patient", "doctor", "nurse", "pharmacy", "technician", "admin");
        if (path.startsWith("/api/pharmacy/")) return roleIn(r, "pharmacy", "admin");

        // Admin and reception routes. Admin is allowed only on explicit paths.
        if (path.equals("/api/admin/mark-appointment-paid")) return roleIn(r, "admin", "receptionist");
        if (path.startsWith("/api/admin/")) return r.equals("admin");
        if (path.startsWith("/api/receptionist/")) return roleIn(r, "receptionist", "admin");
        if (path.startsWith("/api/debug/")) return false;

        // Reports, IPD and follow-up routes.
        if (path.equals("/api/daily-report/send") || path.equals("/api/daily-reports")) return roleIn(r, "doctor", "nurse", "technician", "pharmacy", "admin");
        if (path.equals("/api/operation-reports") || path.equals("/api/operation-reports/update-status")) return roleIn(r, "doctor", "nurse", "admin");
        if (path.equals("/api/birth-reports")) return roleIn(r, "doctor", "nurse", "admin");
        if (path.equals("/api/leave-requests")) return roleIn(r, "doctor", "nurse", "pharmacy", "technician", "receptionist", "admin");
        if (path.equals("/api/admin/leave-requests")) return r.equals("admin");
        if (path.equals("/api/ipd/add-floor") || path.equals("/api/ipd/add-room")) return r.equals("admin");
        if (path.equals("/api/ipd/beds") || path.equals("/api/ipd/admissions") || path.equals("/api/ipd/discharge")) return roleIn(r, "doctor", "nurse", "receptionist", "admin");
        if (path.equals("/api/ipd/followups")) return "GET".equals(m) ? roleIn(r, "patient", "doctor", "nurse", "receptionist", "admin") : roleIn(r, "doctor", "nurse", "receptionist", "admin");
        if (path.equals("/api/ipd/followups/update")) return roleIn(r, "doctor", "nurse", "receptionist", "admin");
        if (path.equals("/api/ipd/followups/schedule-appointment")) return roleIn(r, "doctor", "receptionist", "admin");
        if (path.startsWith("/api/ipd/")) return false;

        // Queue routes.
        if (path.equals("/api/queue/overview")) return roleIn(r, "admin", "receptionist");
        if (path.equals("/api/queue/doctor")) return roleIn(r, "doctor", "admin");
        if (path.equals("/api/queue/nurse")) return roleIn(r, "nurse", "admin");
        if (path.equals("/api/queue/lab")) return roleIn(r, "technician", "admin");
        if (path.equals("/api/queue/pharmacy")) return roleIn(r, "pharmacy", "admin");
        if (path.equals("/api/queue/patient")) return r.equals("patient");

        // Telemedicine: only the assigned doctor and patient may use their own consultation endpoints.
        if (path.equals("/api/telemedicine/referral")) return r.equals("doctor");
        if (path.equals("/api/telemedicine/notes")) return "GET".equals(m) ? roleIn(r, "patient", "doctor") : r.equals("doctor");
        if (path.equals("/api/telemedicine/consultations") || path.equals("/api/telemedicine/meeting")
                || path.equals("/api/telemedicine/chat") || path.equals("/api/telemedicine/patient-history")) return roleIn(r, "patient", "doctor");
        if (path.startsWith("/api/telemedicine/")) return false;

        // Document downloads are restricted by document type. Handler also checks patient ownership.
        if (path.equals("/api/documents/lab-report")) return roleIn(r, "patient", "doctor", "technician", "admin");
        if (path.startsWith("/api/documents/")) return roleIn(r, "patient", "doctor", "pharmacy", "admin");

        // Public API and unknown routes are denied here.
        return false;
    }

    private static void migrateLegacyPassword(String email, String rawPassword) {
        if (email == null || email.isEmpty() || rawPassword == null || rawPassword.isEmpty()) return;
        String[] tables = {"users", "doctors", "nurses", "pharmacy_staff", "lab_technicians", "staff"};
        String newHash = PasswordUtil.hash(rawPassword);
        try (Connection conn = DBConnection.getConnection()) {
            for (String table : tables) {
                try (PreparedStatement sel = conn.prepareStatement(
                        "SELECT password FROM " + table + " WHERE LOWER(email) = LOWER(?)")) {
                    sel.setString(1, email);
                    try (ResultSet rs = sel.executeQuery()) {
                        if (rs.next()) {
                            String stored = rs.getString(1);
                            if (PasswordUtil.needsRehash(stored) && PasswordUtil.verify(rawPassword, stored)) {
                                try (PreparedStatement upd = conn.prepareStatement(
                                        "UPDATE " + table + " SET password = ? WHERE LOWER(email) = LOWER(?)")) {
                                    upd.setString(1, newHash);
                                    upd.setString(2, email);
                                    upd.executeUpdate();
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private static String clientIp(HttpExchange exchange) {
        if (exchange == null) return "unknown";
        if (RateLimiter.trustForwardedFor()) {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.trim().isEmpty()) {
                return forwarded.split(",")[0].trim();
            }
        }
        try {
            if (exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null) {
                return exchange.getRemoteAddress().getAddress().getHostAddress();
            }
        } catch (Exception ignored) {}
        return "unknown";
    }

    private static String rateLimitUserKey(SessionInfo s, HttpExchange exchange) {
        if (s == null) return "ip:" + clientIp(exchange);
        String userId = s.userId == null ? "" : s.userId.trim();
        String email = s.email == null ? "" : s.email.trim().toLowerCase(Locale.ROOT);
        if (userId.isEmpty()) userId = email;
        if (email.isEmpty()) return "user:" + userId;
        return "user:" + userId + "|" + email;
    }

    private static String specificRateLimitCategory(String path, String method) {
        if ("POST".equalsIgnoreCase(method)) {
            if (path.equals("/api/appointments")) return "booking";
            if (path.equals("/api/pharmacy/pay") || path.equals("/api/lab/pay") || path.equals("/api/lab/payments")
                    || path.equals("/api/receptionist/mark-appointment-paid")
                    || path.equals("/api/admin/mark-appointment-paid")) return "payment";
        }
        return null;
    }

    private static void sendRateLimit(HttpExchange exchange, RateLimiter.Decision decision, String category) throws IOException {
        long retry = Math.max(1L, decision.retryAfterSeconds);
        exchange.getResponseHeaders().set("Retry-After", String.valueOf(retry));
        exchange.getResponseHeaders().set("X-RateLimit-Limit", String.valueOf(decision.limit));
        exchange.getResponseHeaders().set("X-RateLimit-Remaining", String.valueOf(decision.remaining));
        String message = "Too many requests. Please try again in " + retry + " seconds.";
        String json = String.format(
                "{\"success\":false,\"rateLimited\":true,\"category\":\"%s\",\"limit\":%d,\"retryAfterSeconds\":%d,\"message\":\"%s\"}",
                escape(category), decision.limit, retry, escape(message));
        send(exchange, 429, "application/json", json);
    }

    private static final com.sun.net.httpserver.Filter requestLoggerFilter = new com.sun.net.httpserver.Filter() {
        @Override
        public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
            System.out.println("[HTTP REQ] " + new Date() + " | Method: " + exchange.getRequestMethod() + " | URI: " + exchange.getRequestURI());
            String path = exchange.getRequestURI() != null ? exchange.getRequestURI().getPath() : null;
            String method = exchange.getRequestMethod();
            if (path != null && path.startsWith("/api/") && !RateLimiter.isExcludedPath(path)) {
                SessionInfo rateSession = getSession(exchange);
                String rateIdentity = rateLimitUserKey(rateSession, exchange);
                RateLimiter.Decision generalLimit = RateLimiter.check("general", rateIdentity);
                if (!generalLimit.allowed) {
                    sendRateLimit(exchange, generalLimit, "general");
                    return;
                }
                String specificCategory = specificRateLimitCategory(path, method);
                if (specificCategory != null) {
                    RateLimiter.Decision specificLimit = RateLimiter.check(specificCategory, rateIdentity);
                    if (!specificLimit.allowed) {
                        sendRateLimit(exchange, specificLimit, specificCategory);
                        return;
                    }
                }
            }
            if (path != null && path.startsWith("/api/") && !isPublicApiPath(path, method)) {
                SessionInfo session = getSession(exchange);
                if (session == null) {
                    send(exchange, 401, "application/json", "{\"success\":false,\"authRequired\":true,\"message\":\"Please sign in to continue.\"}");
                    return;
                }
                if (!roleAllowed(path, method, session.role)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You do not have permission to do this action.\"}");
                    return;
                }
            }
            try {
                chain.doFilter(exchange);
            } catch (Exception ex) {
                System.err.println("[HTTP ERR] Request processing error for " + exchange.getRequestMethod() + " " + exchange.getRequestURI() + ": " + ex.getMessage());
                com.hospital.dao.DBConnection.logSQLException(ex);
                throw ex;
            }
        }

        @Override
        public String description() {
            return "Request Logger Filter";
        }
    };

    private static void addRoute(HttpServer server, String path, HttpHandler handler) {
        server.createContext(path, handler).getFilters().add(requestLoggerFilter);
    }

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", PORT), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));

        // Render & Production Health Check Endpoints
        addRoute(server, "/health", new HealthCheckHandler());
        addRoute(server, "/api/health", new HealthCheckHandler());

        addRoute(server, "/api/login", new LoginHandler());
        addRoute(server, "/api/login-status", new LoginStatusHandler());
        addRoute(server, "/api/logout", new LogoutHandler());
        addRoute(server, "/api/auth/session", new SessionInfoHandler());
        addRoute(server, "/api/register", new RegisterHandler());
        addRoute(server, "/api/send-otp", new OtpHandler());
        addRoute(server, "/api/forgot-password", new ForgotPasswordHandler());
        addRoute(server, "/api/reset-password", new ResetPasswordHandler());
        addRoute(server, "/api/dashboard-stats", new StatsHandler());
        addRoute(server, "/api/activity-logs", new ActivityLogsHandler());
        addRoute(server, "/api/user-timestamps", new UserTimestampsHandler());

        // Multi-Doctor Dynamic Availability APIs
        addRoute(server, "/api/doctors", new DoctorsHandler());
        addRoute(server, "/api/nurses", new NursesHandler());
        addRoute(server, "/api/doctor/toggle-availability", new ToggleAvailabilityHandler());
        addRoute(server, "/api/doctor/update", new UpdateDoctorHandler());
        addRoute(server, "/api/doctor/delete", new DeleteDoctorHandler());
        addRoute(server, "/api/admin/pharmacy-staff", new AdminPharmacyStaffHandler());
        addRoute(server, "/api/admin/lab-technicians", new AdminLabTechniciansHandler());
        addRoute(server, "/api/appointments", new AppointmentsHandler());
        addRoute(server, "/api/appointment/approve", new ApproveAppointmentHandler());
        addRoute(server, "/api/appointment/cancel", new CancelAppointmentHandler());
        addRoute(server, "/api/appointment/status", new UpdateAppointmentStatusHandler());
        addRoute(server, "/api/contact/submit", new ContactSubmitHandler());
        addRoute(server, "/api/admin/contact-queries", new AdminContactQueriesHandler());
        addRoute(server, "/api/admin/export-data", new AdminExportDataHandler());
        addRoute(server, "/api/prescriptions", new PrescriptionsHandler());
        addRoute(server, "/api/doctor/prescribe", new PrescriptionsHandler());

        // Laboratory Module APIs
        addRoute(server, "/api/lab/bookings", new LabBookingsHandler());
        addRoute(server, "/api/lab/payments", new LabPaymentsHandler());
        addRoute(server, "/api/lab/pay", new LabPayHandler());
        addRoute(server, "/api/lab/reports", new LabReportsHandler());

        // Pharmacy Module APIs
        addRoute(server, "/api/pharmacy/orders", new PharmacyOrdersHandler());
        addRoute(server, "/api/pharmacy/order-items", new PharmacyOrderItemsHandler());
        addRoute(server, "/api/pharmacy/generate-bill", new PharmacyGenerateBillHandler());
        addRoute(server, "/api/pharmacy/set-price", new PharmacySetPriceHandler());
        addRoute(server, "/api/pharmacy/pay", new PharmacyPayHandler());
        addRoute(server, "/api/pharmacy/update-status", new PharmacyUpdateStatusHandler());
        addRoute(server, "/api/pharmacy/invoice", new PharmacyInvoiceHandler());
        addRoute(server, "/api/pharmacy/medicines", new PharmacyMedicinesHandler());
        addRoute(server, "/api/pharmacy/available-medicines", new PharmacyAvailableMedicinesHandler());
        addRoute(server, "/api/pharmacy/add-medicine", new PharmacyAddMedicineHandler());
        addRoute(server, "/api/pharmacy/edit-medicine", new PharmacyEditMedicineHandler());
        addRoute(server, "/api/pharmacy/update-stock", new PharmacyUpdateStockHandler());
        addRoute(server, "/api/pharmacy/delete-medicine", new PharmacyDeleteMedicineHandler());
        addRoute(server, "/api/pharmacy/notifications", new PharmacyNotificationsHandler());

        // Admin Medicine Inventory APIs
        addRoute(server, "/api/admin/medicines", new PharmacyMedicinesHandler());
        addRoute(server, "/api/admin/add-medicine", new PharmacyAddMedicineHandler());
        addRoute(server, "/api/admin/edit-medicine", new PharmacyEditMedicineHandler());
        addRoute(server, "/api/admin/update-stock", new PharmacyUpdateStockHandler());
        addRoute(server, "/api/admin/delete-medicine", new PharmacyDeleteMedicineHandler());

        // Admin & Staff Profile Modules
        addRoute(server, "/api/admin/stats", new AdminStatsHandler());
        addRoute(server, "/api/admin/global-search", new AdminGlobalSearchHandler());
        addRoute(server, "/api/admin/staff", new AdminStaffHandler());
        addRoute(server, "/api/staff/profile", new StaffProfileHandler());
        addRoute(server, "/api/account/settings", new AccountSettingsHandler());
        addRoute(server, "/api/admin/departments", new AdminDepartmentsHandler());
        addRoute(server, "/api/admin/settings", new AdminSettingsHandler());
        addRoute(server, "/api/hospital/settings", new HospitalSettingsHandler());
        addRoute(server, "/api/public/settings", new PublicSettingsHandler());
        addRoute(server, "/api/admin/notifications", new AdminNotificationsHandler());
        addRoute(server, "/api/admin/counter-payments", new AdminCounterPaymentsHandler());
        addRoute(server, "/api/admin/mark-appointment-paid", new AdminMarkAppointmentPaidHandler());
        addRoute(server, "/api/receptionist/counter-payments", new AdminCounterPaymentsHandler());
        addRoute(server, "/api/receptionist/mark-appointment-paid", new AdminMarkAppointmentPaidHandler());
        addRoute(server, "/api/patients", new PatientsHandler());
        addRoute(server, "/api/doctor/availability", new DoctorAvailabilityHandler());
        addRoute(server, "/api/patient/notifications", new PatientNotificationsHandler());

        // Telemedicine & Online Consultation APIs
        addRoute(server, "/api/telemedicine/consultations", new TelemedicineConsultationsHandler());
        addRoute(server, "/api/telemedicine/meeting", new TelemedicineMeetingHandler());
        addRoute(server, "/api/telemedicine/notes", new TelemedicineNotesHandler());
        addRoute(server, "/api/telemedicine/chat", new TelemedicineChatHandler());
        addRoute(server, "/api/telemedicine/referral", new TelemedicineReferralHandler());
        addRoute(server, "/api/telemedicine/patient-history", new TelemedicinePatientHistoryHandler());

        // Database Manager Center APIs
        addRoute(server, "/api/admin/db-manager/health", new AdminDbHealthHandler());
        addRoute(server, "/api/admin/db-manager/tables", new AdminDbTablesHandler());
        addRoute(server, "/api/admin/db-manager/table-data", new AdminDbTableDataHandler());
        addRoute(server, "/api/admin/db-manager/query", new AdminDbQueryHandler());
        addRoute(server, "/api/admin/db-manager/add-record", new AdminDbAddRecordHandler());
        addRoute(server, "/api/admin/db-manager/edit-record", new AdminDbEditRecordHandler());
        addRoute(server, "/api/admin/db-manager/delete-record", new AdminDbDeleteRecordHandler());
        addRoute(server, "/api/admin/db-manager/export", new AdminDbExportHandler());
        addRoute(server, "/api/admin/db-manager/backup", new AdminDbBackupHandler());
        addRoute(server, "/api/admin/db-manager/restore", new AdminDbRestoreHandler());

        // Debug Endpoint
        addRoute(server, "/api/debug/database", new DebugDatabaseHandler());

        // Nurse Module APIs
        addRoute(server, "/api/nurse/assigned-patients", new NurseAssignedPatientsHandler());
        addRoute(server, "/api/nurse/vitals", new NurseVitalsHandler());
        addRoute(server, "/api/nurse/notes", new NurseNotesHandler());
        addRoute(server, "/api/nurse/medications", new NurseMedicationsHandler());
        addRoute(server, "/api/nurse/monitoring", new NurseMonitoringHandler());
        addRoute(server, "/api/nurse/shifts", new NurseShiftsHandler());
        addRoute(server, "/api/nurse/injections", new NurseInjectionsHandler());
        addRoute(server, "/api/nurse/inventory-requests", new NurseInventoryHandler());
        addRoute(server, "/api/nurse/emergency-alerts", new NurseEmergencyHandler());
        addRoute(server, "/api/nurse/profile", new NurseProfileHandler());
        addRoute(server, "/api/nurse/dashboard-stats", new NurseDashboardStatsHandler());
        addRoute(server, "/api/doctor/patient-vitals", new DoctorPatientVitalsHandler());

        // Daily Report Module APIs
        addRoute(server, "/api/daily-report/send", new DailyReportSendHandler());
        addRoute(server, "/api/daily-reports", new DailyReportsHandler());

        // Today's Work & Completed History Workflows
        addRoute(server, "/api/doctor/todays-patients", new DoctorTodaysPatientsHandler());
        addRoute(server, "/api/doctor/completed-consultations", new DoctorCompletedConsultationsHandler());
        addRoute(server, "/api/doctor/complete-consultation", new DoctorCompleteConsultationHandler());

        addRoute(server, "/api/nurse/todays-patients", new NurseTodaysPatientsHandler());
        addRoute(server, "/api/nurse/completed-tasks", new NurseCompletedTasksHandler());
        addRoute(server, "/api/nurse/complete-vitals", new NurseCompleteVitalsHandler());

        addRoute(server, "/api/lab/todays-orders", new LabTodaysOrdersHandler());
        addRoute(server, "/api/lab/completed-reports", new LabCompletedReportsHandler());
        addRoute(server, "/api/lab/complete-test", new LabCompleteTestHandler());

        addRoute(server, "/api/pharmacy/todays-prescriptions", new PharmacyTodaysPrescriptionsHandler());
        addRoute(server, "/api/pharmacy/completed-orders", new PharmacyCompletedOrdersHandler());
        addRoute(server, "/api/pharmacy/complete-order", new PharmacyCompleteOrderHandler());

        addRoute(server, "/api/admin/todays-stats", new AdminTodaysStatsHandler());
        addRoute(server, "/api/admin/history", new AdminHistoryHandler());

        addRoute(server, "/api/patient/todays-appointments", new PatientTodaysAppointmentsHandler());
        addRoute(server, "/api/patient/completed-appointments", new PatientCompletedAppointmentsHandler());

        // Option A: Operation Theater & Birth Registry APIs
        addRoute(server, "/api/operation-reports", new OperationReportsHandler());
        addRoute(server, "/api/operation-reports/update-status", new UpdateOperationStatusHandler());
        addRoute(server, "/api/birth-reports", new BirthReportsHandler());
        addRoute(server, "/api/leave-requests", new LeaveRequestsHandler());
        addRoute(server, "/api/admin/leave-requests", new AdminLeaveRequestsHandler());

        // Option B: IPD Bed & Admission Management APIs
        addRoute(server, "/api/ipd/beds", new IpdBedsHandler());
        addRoute(server, "/api/ipd/admissions", new IpdAdmissionsHandler());
        addRoute(server, "/api/ipd/discharge", new IpdDischargeHandler());
        addRoute(server, "/api/ipd/add-floor", new IpdAddFloorHandler());
        addRoute(server, "/api/ipd/add-room", new IpdAddRoomHandler());

        // Smart Queue Prediction APIs
        addRoute(server, "/api/queue/overview", new QueueOverviewHandler());
        addRoute(server, "/api/queue/doctor", new QueueDoctorHandler());
        addRoute(server, "/api/queue/nurse", new QueueNurseHandler());
        addRoute(server, "/api/queue/lab", new QueueLabHandler());
        addRoute(server, "/api/queue/pharmacy", new QueuePharmacyHandler());
        addRoute(server, "/api/queue/patient", new QueuePatientHandler());

        // Post-Discharge Follow-up APIs
        addRoute(server, "/api/ipd/followups", new IpdFollowupsHandler());
        addRoute(server, "/api/ipd/followups/update", new IpdFollowupUpdateHandler());
        addRoute(server, "/api/ipd/followups/schedule-appointment", new IpdFollowupScheduleAppointmentHandler());

        // Bilingual Tamil and English Patient Assistant API
        addRoute(server, "/api/patient/assistant", new PatientAssistantHandler());

        // Database-driven document PDF endpoints (lab report, pharmacy invoice, prescription)
        addRoute(server, "/api/documents/lab-report", new DocumentHandler("lab"));
        addRoute(server, "/api/documents/pharmacy-invoice", new DocumentHandler("invoice"));
        addRoute(server, "/api/documents/prescription", new DocumentHandler("prescription"));
        addRoute(server, "/api/lab/pos-booking", new LabPosBookingHandler());
        addRoute(server, "/api/pharmacy/pos-sale", new PharmacyPosSaleHandler());


        // Seed initial demo Pharmacy Orders if empty
        if (pharmacyOrderDAO.getAllOrders().isEmpty()) {
            PharmacyOrder seedOrder1 = new PharmacyOrder("ORD-100841", "PHA-2026-00125", "PT100842", "DOC10084",
                    "RX-908124", "TK-1001", 640.50, "Unpaid", "Prescription Received", "UPI", "", "2026-07-29 10:15");
            List<PharmacyOrderItem> seedItems1 = new ArrayList<>();
            seedItems1.add(new PharmacyOrderItem("ITM-101", "ORD-100841", "MED101", "Paracetamol 650mg", "650mg",
                    "After Food", 1, 0, 1, "5 Days", 10, 40.0, 80.0));
            seedItems1.add(new PharmacyOrderItem("ITM-102", "ORD-100841", "MED102", "Amoxicillin 500mg", "500mg",
                    "After Food", 1, 0, 1, "5 Days", 10, 180.0, 180.0));
            seedItems1.add(new PharmacyOrderItem("ITM-103", "ORD-100841", "MED103", "Vitamin D3 60K", "60K IU",
                    "After Food", 0, 1, 0, "4 Weeks", 1, 350.0, 350.0));
            pharmacyOrderDAO.createOrder(seedOrder1, seedItems1);
        }

        // Seed initial demo Doctors if empty
        DoctorDAO doctorDAO = new DoctorDAO();
        List<Doctor> docs = DoctorDirectoryCache.getDoctors();
        System.out.println("=========================================================");
        System.out.println(" [SERVER INIT] Live Doctors persisted in DB: " + docs.size());
        System.out.println("=========================================================");

        server.createContext("/", new StaticFileHandler());

        server.start();
        System.out.println("=========================================================");
        System.out.println(" Niramaya Smart Hospital Server Running (JDBC & REST APIs Active)");
        System.out.println(" Open: http://localhost:" + PORT + "/");
        System.out.println("=========================================================");
    }

    // Static file handler
    static class StaticFileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String requestPath = exchange.getRequestURI().getPath();
            if (requestPath == null || requestPath.equals("/") || requestPath.trim().isEmpty()) {
                requestPath = "/index.html";
            }

            // Separate portal routes. The old combined login page now redirects to the Patient Portal.
            if (requestPath.equals("/login") || requestPath.equals("/login.html")
                    || requestPath.equals("/patient") || requestPath.equals("/patient/")) {
                sendRedirect(exchange, "/patient/login");
                return;
            }
            if (requestPath.equals("/register") || requestPath.equals("/register.html")) {
                sendRedirect(exchange, "/patient/register");
                return;
            }
            if (requestPath.equals("/admin") || requestPath.equals("/admin/")) {
                sendRedirect(exchange, "/admin/login");
                return;
            }
            if (requestPath.equals("/admin/register") || requestPath.equals("/admin/register.html")) {
                send(exchange, 404, "text/plain", "404 Not Found");
                return;
            }

            // Generated medical reports need a signed-in user and a valid role.
            boolean isReportRequest = requestPath.startsWith("/Reports/") || requestPath.startsWith("/reports/");
            boolean patientReportRequest = false;
            boolean reportDynamicAuthorized = false;
            if (isReportRequest) {
                SessionInfo reportSession = getSession(exchange);
                if (reportSession == null) {
                    send(exchange, 401, "application/json", "{\"success\":false,\"authRequired\":true,\"message\":\"Please sign in to view reports.\"}");
                    return;
                }
                String reportRole = normalizeRoleName(reportSession.role);
                if (requestPath.toLowerCase(Locale.ROOT).contains("backup")) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"Backup files cannot be downloaded from this path.\"}");
                    return;
                }
                if ("patient".equals(reportRole)) {
                    patientReportRequest = true;
                } else if (!isStaffPortalRole(reportRole)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You do not have permission to view reports.\"}");
                    return;
                }
            }

            // Remove leading slash for safe cross-platform resolution
            String cleanPath = requestPath.startsWith("/") ? requestPath.substring(1) : requestPath;
            Path filePath = PUBLIC_DIR.resolve(cleanPath).normalize();
            if (!filePath.startsWith(PUBLIC_DIR)) {
                send(exchange, 403, "text/plain", "403 Forbidden");
                return;
            }

            // Fallback check directly in public/ folder
            if (!Files.exists(filePath)) {
                Path fallbackPath = Paths.get("public", cleanPath).toAbsolutePath().normalize();
                if (fallbackPath.startsWith(PUBLIC_DIR)) filePath = fallbackPath;
            }

            // Clean URLs such as /patient/login map to patient/login.html
            if (!Files.exists(filePath) && !cleanPath.endsWith("/")) {
                String lastSeg = cleanPath.contains("/") ? cleanPath.substring(cleanPath.lastIndexOf('/') + 1) : cleanPath;
                if (!lastSeg.contains(".")) {
                    Path htmlPath = PUBLIC_DIR.resolve(cleanPath + ".html").normalize();
                    if (htmlPath.startsWith(PUBLIC_DIR) && Files.exists(htmlPath)) filePath = htmlPath;
                }
            }

            // Server-side protection for role dashboards (direct URL access)
            if (Files.exists(filePath) && !Files.isDirectory(filePath)) {
                String servedName = filePath.getFileName().toString().toLowerCase();
                List<String> requiredRoles = protectedPageRoles(servedName);
                if (requiredRoles != null) {
                    SessionInfo pageSession = getSession(exchange);
                    if (pageSession == null) {
                        sendRedirect(exchange, requiredRoles.contains("patient") ? "/patient/login" : "/admin/login");
                        return;
                    }
                    String sessionRole = normalizeRoleName(pageSession.role);
                    if (!requiredRoles.contains(sessionRole)) {
                        String ownDash = dashboardPathForRole(sessionRole);
                        if (ownDash != null && !ownDash.equals("/" + servedName)) {
                            sendRedirect(exchange, ownDash);
                        } else {
                            sendRedirect(exchange, "patient".equals(sessionRole) ? "/patient/login" : "/admin/login");
                        }
                        return;
                    }
                }
            }

            // Check if requesting from root Reports directory
            if (!Files.exists(filePath)
                    && (requestPath.startsWith("/Reports/") || requestPath.startsWith("/reports/"))) {
                String sub = requestPath.replaceFirst("(?i)^/reports/", "");
                Path reportPath = REPORTS_DIR.resolve(sub).normalize();
                if (!reportPath.startsWith(REPORTS_DIR)) {
                    send(exchange, 403, "text/plain", "403 Forbidden");
                    return;
                }
                filePath = reportPath;
                if (!Files.exists(filePath)) {
                    Path pubReportPath = PUBLIC_DIR.resolve("Reports").resolve(sub).normalize();
                    if (pubReportPath.startsWith(PUBLIC_DIR)) filePath = pubReportPath;
                }
            }

            // DATABASE-DRIVEN DOCUMENT GENERATION (always rebuild from current DB records)
            if (requestPath.startsWith("/Reports/") || requestPath.startsWith("/reports/")) {
                String sub = requestPath.replaceFirst("(?i)^/reports/", "");
                String cleanSub = sub.toLowerCase();
                SessionInfo docSession = getSession(exchange);
                String docRole = docSession != null ? normalizeRoleName(docSession.role) : "";
                String docUserId = docSession != null && docSession.userId != null ? docSession.userId.trim() : "";
                try {
                    if (cleanSub.contains("labreport") || cleanSub.startsWith("labreport")) {
                        String repId = extractLastToken(sub);
                        com.hospital.model.LabReport rep = null;
                        if (!repId.isEmpty()) {
                            rep = labReportDAO.getReportById(repId);
                        }
                        if (rep == null) {
                            List<com.hospital.model.LabReport> allReps = labReportDAO.getAllReports();
                            for (com.hospital.model.LabReport r : allReps) {
                                if (sub.equalsIgnoreCase(r.getReportFile()) || (r.getReportId() != null && sub.contains(r.getReportId()))) {
                                    rep = r;
                                    break;
                                }
                            }
                        }
                        if (rep != null) {
                            if ("patient".equals(docRole) && (rep.getPatientId() == null || !rep.getPatientId().trim().equalsIgnoreCase(docUserId))) {
                                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only access your own documents.\"}");
                                return;
                            }
                            reportDynamicAuthorized = true;
                            File gen = com.hospital.service.PDFGenerator.generateReportPDF(rep, null);
                            if (gen != null && gen.exists()) {
                                filePath = gen.toPath();
                                if (queryIsDownload(exchange) && "patient".equals(docRole)) {
                                    try { labReportDAO.logDownload(rep.getReportId()); } catch (Exception ignored) {}
                                }
                            }
                        }
                    } else if (cleanSub.contains("invoice") || cleanSub.contains("pharmacy")) {
                        String tokenOrId = extractLastToken(sub);
                        String[] parts = sub.replace(".pdf", "").replace(".html", "").split("_");
                        com.hospital.model.PharmacyOrder ord = pharmacyOrderDAO.getOrderById(tokenOrId);
                        if (ord == null && parts.length > 2) {
                            ord = pharmacyOrderDAO.getOrderById(parts[1]);
                        }
                        if (ord == null) {
                            for (com.hospital.model.PharmacyOrder o : pharmacyOrderDAO.getAllOrders()) {
                                if (tokenOrId.equalsIgnoreCase(o.getPharmacyToken()) || tokenOrId.equalsIgnoreCase(o.getOrderId())) {
                                    ord = o;
                                    break;
                                }
                            }
                        }
                        if (ord != null) {
                            if ("patient".equals(docRole) && (ord.getPatientId() == null || !ord.getPatientId().trim().equalsIgnoreCase(docUserId))) {
                                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only access your own documents.\"}");
                                return;
                            }
                            reportDynamicAuthorized = true;
                            List<com.hospital.model.PharmacyOrderItem> items = pharmacyOrderDAO.getOrderItems(ord.getOrderId());
                            File gen = com.hospital.service.PDFGenerator.generatePharmacyInvoicePDF(ord, items, null, null);
                            if (gen != null && gen.exists()) {
                                filePath = gen.toPath();
                                if (queryIsDownload(exchange) && "patient".equals(docRole)) {
                                    try { pharmacyOrderDAO.logInvoiceDownload(ord.getOrderId()); } catch (Exception ignored) {}
                                }
                            }
                        }
                    } else if (cleanSub.contains("prescription") || cleanSub.startsWith("rx")) {
                        String rxId = extractLastToken(sub);
                        com.hospital.model.Prescription rx = prescriptionDAO.getPrescriptionById(rxId);
                        if (rx != null) {
                            if ("patient".equals(docRole) && (rx.getPatientId() == null || !rx.getPatientId().trim().equalsIgnoreCase(docUserId))) {
                                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only access your own documents.\"}");
                                return;
                            }
                            reportDynamicAuthorized = true;
                            File gen = com.hospital.service.PDFGenerator.generatePrescriptionPDF(rx);
                            if (gen != null && gen.exists()) {
                                filePath = gen.toPath();
                                if (queryIsDownload(exchange) && "patient".equals(docRole)) {
                                    try { prescriptionDAO.logDownload(rx.getPrescriptionId()); } catch (Exception ignored) {}
                                }
                            }
                        }
                    }
                } catch (Exception recEx) {
                    System.err.println("[Document Recovery Error] " + recEx.getMessage());
                }
            }

            if (patientReportRequest && !reportDynamicAuthorized) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only access your own documents.\"}");
                return;
            }
            if (!Files.exists(filePath) || Files.isDirectory(filePath)) {
                send(exchange, 404, "text/plain", "404 Not Found");
                return;
            }

            byte[] bytes = Files.readAllBytes(filePath);
            String ct = contentType(filePath.toString());
            // If file contains HTML markers, ensure text/html is served for browser preview
            if (bytes.length > 4 && bytes[0] == '<') {
                ct = "text/html; charset=utf-8";
            } else if (bytes.length > 4 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F') {
                ct = "application/pdf";
            }

            exchange.getResponseHeaders().set("Content-Type", ct);
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");

            String query = exchange.getRequestURI().getQuery();
            boolean isDownload = query != null && (query.contains("download=true") || query.contains("download=1"));
            String fileName = filePath.getFileName().toString();
            if (isDownload) {
                exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
            } else {
                exchange.getResponseHeaders().set("Content-Disposition", "inline; filename=\"" + fileName + "\"");
            }

            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private String contentType(String path) {
            String lower = path.toLowerCase();
            if (lower.endsWith(".html") || lower.endsWith(".htm"))
                return "text/html; charset=utf-8";
            if (lower.endsWith(".css"))
                return "text/css; charset=utf-8";
            if (lower.endsWith(".js") || lower.endsWith(".mjs"))
                return "application/javascript; charset=utf-8";
            if (lower.endsWith(".png"))
                return "image/png";
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
                return "image/jpeg";
            if (lower.endsWith(".webp"))
                return "image/webp";
            if (lower.endsWith(".svg"))
                return "image/svg+xml";
            if (lower.endsWith(".ico"))
                return "image/x-icon";
            if (lower.endsWith(".pdf"))
                return "application/pdf";
            return "application/octet-stream";
        }
    }

    // GET /health and /api/health (Render Production Health Checks)
    static class HealthCheckHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            boolean dbConnected = false;
            try (Connection conn = DBConnection.getConnection()) {
                dbConnected = (conn != null && !conn.isClosed() && conn.isValid(2));
            } catch (Exception ignored) {}
            String json = String.format(
                    "{\"status\":\"UP\",\"service\":\"Niramaya Smart Hospital Management System\",\"port\":%d,\"database\":\"%s\",\"timestamp\":%d}",
                    PORT, dbConnected ? "CONNECTED" : "DEGRADED", System.currentTimeMillis());
            send(exchange, 200, "application/json", json);
        }
    }

    // Finds a patient by patient ID, email, or mobile number (with or without +91/spaces)
    private static Patient resolvePatientForLogin(String identifier) {
        if (identifier == null || identifier.trim().isEmpty()) return null;
        String id = identifier.trim();
        String lower = id.toLowerCase();
        String sql = "SELECT * FROM patients WHERE LOWER(patient_id) = ? OR LOWER(email) = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, lower);
            ps.setString(2, lower);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new Patient(rs.getString("patient_id"), rs.getString("name"), rs.getString("email"),
                            rs.getString("phone"), rs.getInt("age"), rs.getString("gender"), rs.getString("blood_group"));
                }
            }
        } catch (Exception ignored) {}
        String digits = id.replaceAll("[^0-9]", "");
        if (digits.length() > 10) digits = digits.substring(digits.length() - 10);
        if (digits.length() >= 10) {
            try {
                for (Patient p : patientDAO.getAllPatients()) {
                    String pd = p.getPhone() == null ? "" : p.getPhone().replaceAll("[^0-9]", "");
                    if (pd.length() > 10) pd = pd.substring(pd.length() - 10);
                    if (pd.length() >= 10 && pd.equals(digits)) return p;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    // POST /api/login
    static class LoginHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            String email = fields.getOrDefault("identifier", fields.getOrDefault("email", "")).trim().toLowerCase();
            String password = fields.getOrDefault("password", "");
            String portal = fields.getOrDefault("portal", "").trim().toLowerCase();
            String hashedPassword = hashPassword(password);

            if (email.isEmpty()) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Account email or identifier is required.\"}");
                return;
            }

            RateLimiter.Decision loginLimit = RateLimiter.check("login", "account:" + email + "|ip:" + clientIp(exchange));
            if (!loginLimit.allowed) {
                sendRateLimit(exchange, loginLimit, "login");
                return;
            }

            // 1. Strict Server-Side Daily Failed Login Lockout Check (Asia/Kolkata timezone)
            if (loginSecurityDAO.isAccountLocked(email)) {
                String lockMsg = "You have reached the maximum of 5 failed login attempts for today. Please try again tomorrow.";
                String json = String.format(
                    "{\"success\":false,\"locked\":true,\"remainingAttempts\":0,\"failedCount\":5,\"message\":\"%s\"}",
                    escape(lockMsg));
                send(exchange, 200, "application/json", json);
                return;
            }

            boolean authenticated = false;
            String role = "";
            String name = "";
            String phone = "";
            String userId = "";
            String age = "30";
            String gender = "Male";

            // Smart role-guided lookup to find matching user on the very first query
            boolean isPatientPortal = "patient".equals(portal);
            boolean checkDocFirst = email.contains("doctor") || email.endsWith("@doctor.in") || email.startsWith("doc");
            boolean checkPharmFirst = email.contains("pharmacy") || email.endsWith("@pharmacy.in") || email.startsWith("pha");
            boolean checkLabFirst = email.contains("lab") || email.contains("tech") || email.endsWith("@tech.in") || email.startsWith("lab") || email.startsWith("tech");
            boolean checkNurseFirst = email.contains("nurse") || email.endsWith("@nurse.in") || email.startsWith("nur");
            boolean checkStaffFirst = email.contains("admin") || email.contains("staff") || email.contains("reception") || email.startsWith("adm") || email.startsWith("emp");

            // Priority check for targeted role
            if (!authenticated && checkDocFirst) {
                Doctor doc = doctorDAO.getDoctorByIdOrEmail(email);
                if (doc != null && PasswordUtil.verify(password, doc.getPassword())) {
                    authenticated = true;
                    role = "doctor";
                    name = doc.getName();
                    phone = doc.getPhone();
                    userId = doc.getDoctorId();
                    age = String.valueOf(doc.getAge());
                    gender = doc.getGender();
                }
            }

            if (!authenticated && checkPharmFirst) {
                PharmacyStaff staff = pharmacyStaffDAO.getStaffByEmail(email);
                if (staff != null && PasswordUtil.verify(password, staff.getPassword())) {
                    authenticated = true;
                    role = "pharmacy";
                    name = staff.getName();
                    phone = staff.getPhone();
                    userId = staff.getStaffId();
                    age = String.valueOf(staff.getAge());
                    gender = staff.getGender();
                }
            }

            if (!authenticated && checkLabFirst) {
                LabTechnician tech = labTechnicianDAO.getTechnicianByEmail(email);
                if (tech != null && PasswordUtil.verify(password, tech.getPassword())) {
                    authenticated = true;
                    role = "technician";
                    name = tech.getName();
                    phone = tech.getPhone();
                    userId = tech.getTechnicianId();
                    age = String.valueOf(tech.getAge());
                }
            }

            if (!authenticated && checkNurseFirst) {
                Nurse nurse = nurseDAO.getNurseByEmail(email);
                if (nurse != null && PasswordUtil.verify(password, nurse.getPassword())) {
                    authenticated = true;
                    role = "nurse";
                    name = nurse.getName();
                    phone = nurse.getPhone();
                    userId = nurse.getNurseId();
                    age = "28";
                    gender = nurse.getGender() != null ? nurse.getGender() : "Female";
                }
            }

            if (!authenticated && checkStaffFirst) {
                Staff staffMember = staffDAO.getStaffByCodeOrEmail(email);
                if (staffMember != null) {
                    String sPass = staffMember.getPassword();
                    if (sPass != null && !sPass.isEmpty() && PasswordUtil.verify(password, sPass)) {
                        authenticated = true;
                        String stRole = staffMember.getRole();
                        if (stRole == null || stRole.isEmpty()) stRole = "staff";
                        role = stRole.toLowerCase();
                        name = staffMember.getFullName();
                        phone = staffMember.getMobile();
                        userId = staffMember.getEmployeeCode();
                    }
                }
            }

            // Resolve patient by patient ID / mobile number / email so any of them can log in
            String userEmailKey = email;
            Patient loginPatient = resolvePatientForLogin(email);
            if (loginPatient != null && loginPatient.getEmail() != null && !loginPatient.getEmail().isEmpty()) {
                userEmailKey = loginPatient.getEmail().trim().toLowerCase();
            }

            // Default check in users table (primary for patients)
            if (!authenticated) {
                String userSql = "SELECT * FROM users WHERE LOWER(email) = LOWER(?)";
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement(userSql)) {
                    ps.setString(1, userEmailKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String dbPass = rs.getString("password");
                            if (PasswordUtil.verify(password, dbPass)) {
                                authenticated = true;
                                role = rs.getString("role");
                                name = rs.getString("name");
                                phone = rs.getString("phone");
                            }
                        }
                    }
                } catch (SQLException e) {
                    System.err.println("Login DB check error in users table: " + e.getMessage());
                }
            }

            if (authenticated && "patient".equalsIgnoreCase(role)) {
                if (loginPatient == null) loginPatient = patientDAO.getPatientByIdOrEmail(userEmailKey);
                if (loginPatient == null) loginPatient = patientDAO.getPatientByIdOrEmail(email);
                if (loginPatient != null) {
                    name = loginPatient.getName() != null ? loginPatient.getName() : name;
                    phone = loginPatient.getPhone() != null ? loginPatient.getPhone() : phone;
                    userId = loginPatient.getPatientId();
                    age = String.valueOf(loginPatient.getAge());
                    gender = loginPatient.getGender() != null ? loginPatient.getGender() : gender;
                }
            }

            // Fallback checks across remaining tables if still not authenticated
            if (!authenticated && !checkDocFirst) {
                Doctor doc = doctorDAO.getDoctorByIdOrEmail(email);
                if (doc != null && PasswordUtil.verify(password, doc.getPassword())) {
                    authenticated = true;
                    role = "doctor";
                    name = doc.getName();
                    phone = doc.getPhone();
                    userId = doc.getDoctorId();
                    age = String.valueOf(doc.getAge());
                    gender = doc.getGender();
                }
            }

            if (!authenticated && !checkPharmFirst) {
                PharmacyStaff staff = pharmacyStaffDAO.getStaffByEmail(email);
                if (staff != null && PasswordUtil.verify(password, staff.getPassword())) {
                    authenticated = true;
                    role = "pharmacy";
                    name = staff.getName();
                    phone = staff.getPhone();
                    userId = staff.getStaffId();
                    age = String.valueOf(staff.getAge());
                    gender = staff.getGender();
                }
            }

            if (!authenticated && !checkLabFirst) {
                LabTechnician tech = labTechnicianDAO.getTechnicianByEmail(email);
                if (tech != null && PasswordUtil.verify(password, tech.getPassword())) {
                    authenticated = true;
                    role = "technician";
                    name = tech.getName();
                    phone = tech.getPhone();
                    userId = tech.getTechnicianId();
                    age = String.valueOf(tech.getAge());
                }
            }

            if (!authenticated && !checkNurseFirst) {
                Nurse nurse = nurseDAO.getNurseByEmail(email);
                if (nurse != null && PasswordUtil.verify(password, nurse.getPassword())) {
                    authenticated = true;
                    role = "nurse";
                    name = nurse.getName();
                    phone = nurse.getPhone();
                    userId = nurse.getNurseId();
                    age = "28";
                    gender = nurse.getGender() != null ? nurse.getGender() : "Female";
                }
            }

            if (!authenticated && !checkStaffFirst) {
                Staff staffMember = staffDAO.getStaffByCodeOrEmail(email);
                if (staffMember != null) {
                    String sPass = staffMember.getPassword();
                    if (sPass != null && !sPass.isEmpty() && PasswordUtil.verify(password, sPass)) {
                        authenticated = true;
                        String stRole = staffMember.getRole();
                        if (stRole == null || stRole.isEmpty()) stRole = "staff";
                        role = stRole.toLowerCase();
                        name = staffMember.getFullName();
                        phone = staffMember.getMobile();
                        userId = staffMember.getEmployeeCode();
                    }
                }
            }

            // Hardcoded default admin credentials are not accepted. Admin accounts must use a real password.
            if (authenticated && "admin".equals(normalizeRoleName(role)) && "demo1234".equals(password)) {
                authenticated = false;
                role = "";
                name = "";
                phone = "";
                userId = "";
            }

            if (authenticated) {
                String cleanRole = normalizeRoleName(role);

                // Role-based cross-portal enforcement (the role comes from the server database only)
                if ("patient".equals(portal) && !"patient".equals(cleanRole)) {
                    String mismatchMsg = "This account is not authorized for the Patient Portal. Please use Administration Login.";
                    String json = String.format("{\"success\":false,\"roleMismatch\":true,\"message\":\"%s\"}", escape(mismatchMsg));
                    send(exchange, 200, "application/json", json);
                    return;
                }

                if (("admin".equals(portal) || "staff".equals(portal)) && !isStaffPortalRole(cleanRole)) {
                    String mismatchMsg = "This account is not authorized for the Administration Portal. Only hospital staff accounts may sign in here. Patients must use Patient Login.";
                    String json = String.format("{\"success\":false,\"roleMismatch\":true,\"message\":\"%s\"}", escape(mismatchMsg));
                    send(exchange, 200, "application/json", json);
                    return;
                }

                // Determine target dashboard from the server-side role
                String targetDash = dashboardPathForRole(cleanRole);
                if (targetDash == null) targetDash = "/dashboard.html";
                if (targetDash.startsWith("/")) targetDash = targetDash.substring(1);

                final String finalUserId = userId.isEmpty() ? userEmailKey : userId;
                migrateLegacyPassword(userEmailKey, password);
                final String finalName = name;
                final String finalRole = cleanRole;
                java.util.concurrent.CompletableFuture.runAsync(() -> 
                    activityLogDAO.logActivity(finalUserId, finalName, finalRole, "AUTH", "User Login", "Success", "127.0.0.1")
                );

                // Note: Daily failed attempts history is intentionally preserved as per specification
                int currentFailures = loginSecurityDAO.getFailedAttempts(email);
                int remainingAttempts = Math.max(0, LoginSecurityDAO.MAX_FAILED_ATTEMPTS - currentFailures);

                exchange.getResponseHeaders().add("Set-Cookie", sessionCookie(createSession(userEmailKey, cleanRole, name, finalUserId), cleanRole));
                String json = String.format(
                    "{\"success\":true,\"role\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"age\":\"%s\",\"gender\":\"%s\",\"weight\":\"70\",\"height\":\"170\",\"phone\":\"%s\",\"patientId\":\"%s\",\"targetDashboard\":\"%s\",\"remainingAttempts\":%d,\"isNewUser\":false}",
                    escape(cleanRole), escape(name), escape(userEmailKey), escape(age), escape(gender), escape(phone), escape(userId.isEmpty() ? "PT1001" : userId), escape(targetDash), remainingAttempts);
                send(exchange, 200, "application/json", json);
            } else {
                // Record failed login attempt atomically in server database
                int failedCount = loginSecurityDAO.recordFailedAttempt(email);
                int remaining = Math.max(0, LoginSecurityDAO.MAX_FAILED_ATTEMPTS - failedCount);
                boolean locked = failedCount >= LoginSecurityDAO.MAX_FAILED_ATTEMPTS;
                String exactMessage = LoginSecurityDAO.getRemainingAttemptsMessage(failedCount);

                java.util.concurrent.CompletableFuture.runAsync(() -> 
                    activityLogDAO.logActivity(email, "Unknown", "Visitor", "AUTH", "Login Attempt Failed (" + failedCount + "/5)", "Failed", "127.0.0.1")
                );

                String json = String.format(
                    "{\"success\":false,\"remainingAttempts\":%d,\"failedCount\":%d,\"locked\":%b,\"message\":\"%s\"}",
                    remaining, failedCount, locked, escape(exactMessage));
                send(exchange, 200, "application/json", json);
            }
        }
    }

    // GET / POST /api/login-status - Query remaining attempts and lockout state for account without consuming an attempt
    static class LoginStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String email = "";
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                email = fields.getOrDefault("email", "").trim().toLowerCase();
            } else {
                String query = exchange.getRequestURI().getQuery();
                if (query != null && query.contains("email=")) {
                    email = query.split("email=")[1].split("&")[0].trim().toLowerCase();
                    try {
                        email = URLDecoder.decode(email, StandardCharsets.UTF_8.name()).trim().toLowerCase();
                    } catch (Exception ignored) {}
                }
            }

            int failedCount = loginSecurityDAO.getFailedAttempts(email);
            int remaining = Math.max(0, LoginSecurityDAO.MAX_FAILED_ATTEMPTS - failedCount);
            boolean locked = loginSecurityDAO.isAccountLocked(email);
            String message = locked 
                ? "You have reached the maximum of 5 failed login attempts for today. Please try again tomorrow."
                : (failedCount > 0 ? LoginSecurityDAO.getRemainingAttemptsMessage(failedCount) : "");

            String json = String.format(
                "{\"success\":true,\"email\":\"%s\",\"failedCount\":%d,\"remainingAttempts\":%d,\"locked\":%b,\"date\":\"%s\",\"message\":\"%s\"}",
                escape(email), failedCount, remaining, locked, loginSecurityDAO.getCurrentKolkataDate(), escape(message));
            send(exchange, 200, "application/json", json);
        }
    }

    // POST /api/register
    static class RegisterHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            String name = fields.getOrDefault("name", "").trim();
            String phone = fields.getOrDefault("phone", "").trim();
            String ageStr = fields.getOrDefault("age", "").trim();
            String gender = fields.getOrDefault("gender", "").trim();
            String email = fields.getOrDefault("email", "").trim().toLowerCase();
            String password = fields.getOrDefault("password", "");
            String confirmPassword = fields.getOrDefault("confirmPassword", fields.getOrDefault("confirm_password", "")).trim();
            String termsRaw = fields.getOrDefault("terms", fields.getOrDefault("termsAccepted", "")).trim().toLowerCase();
            String qualification = fields.getOrDefault("qualification", "").trim();
            String roleReq = fields.getOrDefault("role", "patient").trim().toLowerCase();

            // Public self-registration is for patients only. Staff accounts are created by an Admin
            // through the existing staff management workflow (/api/admin/staff).
            if (!roleReq.isEmpty() && !"patient".equals(roleReq)) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"Public registration is only available for patients. Staff accounts are created by the hospital administrator.\"}");
                return;
            }
            String role = "patient";

            // Validate fields per role
            String phoneDigits = phone.replaceAll("[^0-9]", "");
            if (phoneDigits.length() > 10) phoneDigits = phoneDigits.substring(phoneDigits.length() - 10);
            if ("patient".equals(role)) {
                int parsedAge = 0;
                try { parsedAge = Integer.parseInt(ageStr); } catch (Exception ignored) {}
                boolean termsOk = termsRaw.equals("true") || termsRaw.equals("on") || termsRaw.equals("1") || termsRaw.equals("yes");
                boolean emailOk = email.isEmpty() || email.contains("@");
                if (name.isEmpty() || phoneDigits.length() != 10 || parsedAge < 1 || parsedAge > 120 || gender.isEmpty()
                        || password.length() < 6 || !password.equals(confirmPassword) || !termsOk || !emailOk) {
                    send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Please fill all required fields correctly: Full Name, Gender, Age (1-120), 10-digit Mobile Number, Password (minimum 6 characters, both entries must match), and accept the Terms and Conditions.\"}");
                    return;
                }
            } else {
                if (name.isEmpty() || phone.isEmpty() || email.isEmpty() || password.isEmpty() || qualification.isEmpty()) {
                    send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"All fields (Full Name, Phone Number, Age, Gender, Email, Password, Qualification) are mandatory!\"}");
                    return;
                }
            }

            // Duplicate checks (mobile number and email) in the database
            boolean duplicate = false;
            String duplicateMsg = "";
            if ("patient".equals(role)) {
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement("SELECT patient_id FROM patients WHERE REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(COALESCE(phone,''),' ',''),'-',''),'+',''),'(',''),')','') LIKE ?")) {
                    ps.setString(1, "%" + phoneDigits);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            duplicate = true;
                            duplicateMsg = "This mobile number is already registered. Please log in with this mobile number.";
                        }
                    }
                } catch (SQLException e) {
                    System.err.println("Error checking duplicate patient phone: " + e.getMessage());
                }
            }
            if (!duplicate && !email.isEmpty()) {
                String checkSql = "SELECT email FROM users WHERE LOWER(email) = LOWER(?) UNION SELECT email FROM patients WHERE LOWER(email) = LOWER(?) UNION SELECT email FROM doctors WHERE LOWER(email) = LOWER(?) UNION SELECT email FROM pharmacy_staff WHERE LOWER(email) = LOWER(?) UNION SELECT email FROM lab_technicians WHERE LOWER(email) = LOWER(?)";
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement(checkSql)) {
                    ps.setString(1, email);
                    ps.setString(2, email);
                    ps.setString(3, email);
                    ps.setString(4, email);
                    ps.setString(5, email);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            duplicate = true;
                            duplicateMsg = "Duplicate email! An account with email address '" + email + "' is already registered.";
                        }
                    }
                } catch (SQLException e) {
                    System.err.println("Error checking duplicate email: " + e.getMessage());
                }
            }

            if (duplicate) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"" + escape(duplicateMsg) + "\"}");
                return;
            }

            int age = 30;
            try { age = Integer.parseInt(ageStr); } catch (Exception ignored) {}

            String hashedPassword = hashPassword(password);

            String nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            boolean success = false;
            String assignedId = "";

            if ("doctor".equals(role)) {
                assignedId = "DOC" + (1000 + new Random().nextInt(9000));
                String docName = name.toLowerCase().startsWith("dr.") ? name : "Dr. " + name;
                String category = fields.getOrDefault("category", fields.getOrDefault("specialization", fields.getOrDefault("department", "Cardiology"))).trim();
                String feeStr = fields.getOrDefault("consultationFees", fields.getOrDefault("consultation_fees", "500")).trim();
                double fee = 500.0;
                try { fee = Double.parseDouble(feeStr); } catch (Exception ignored) {}
                String workingDays = fields.getOrDefault("workingDays", fields.getOrDefault("working_days", "Monday - Saturday")).trim();
                String workingHours = fields.getOrDefault("workingHours", fields.getOrDefault("working_hours", "10:00 AM - 05:00 PM")).trim();

                Doctor doc = new Doctor(assignedId, docName, phone, age, gender, email, hashedPassword, qualification, category, fee, workingDays, workingHours, "Online", true, nowStr);
                success = doctorDAO.createDoctor(doc);

            } else if ("pharmacy".equals(role)) {
                assignedId = "PHA" + (1000 + new Random().nextInt(9000));
                PharmacyStaff staff = new PharmacyStaff(assignedId, name, phone, age, gender, email, hashedPassword, qualification, nowStr);
                success = pharmacyStaffDAO.insertStaff(staff);

            } else if ("technician".equals(role)) {
                assignedId = "LAB" + (1000 + new Random().nextInt(9000));
                LabTechnician tech = new LabTechnician(assignedId, name, phone, age, gender, email, hashedPassword, qualification, nowStr);
                success = labTechnicianDAO.insertTechnician(tech);

            } else if ("nurse".equals(role)) {
                assignedId = "NUR" + (1000 + new Random().nextInt(9000));
                String dept = fields.getOrDefault("department", "General Ward").trim();
                String shift = fields.getOrDefault("shift", "Morning").trim();
                String expStr = fields.getOrDefault("experienceYears", fields.getOrDefault("experience_years", "3")).trim();
                int expYears = 3;
                try { expYears = Integer.parseInt(expStr); } catch (Exception ignored) {}
                Nurse nurse = new Nurse(assignedId, assignedId, name, gender, "1995-01-01", phone, email, dept, qualification, expYears, shift, nowStr, "Healthcare Enclave", hashedPassword);
                success = nurseDAO.createNurse(nurse);

            } else {
                assignedId = "PT" + (100000 + new Random().nextInt(900000));
                if (email.isEmpty()) email = assignedId.toLowerCase() + "@patient.niramaya.local";
                Patient p = new Patient(assignedId, name, email, phone, age, gender, "");
                boolean patientOk = patientDAO.createPatient(p);
                boolean userOk = false;
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement(DBConnection.isPostgreSQL() ?
                         "INSERT INTO users (email, password, role, name, phone) VALUES (?, ?, 'patient', ?, ?) ON CONFLICT (email) DO NOTHING" :
                         "INSERT OR IGNORE INTO users (email, password, role, name, phone) VALUES (?, ?, 'patient', ?, ?)")) {
                    ps.setString(1, email);
                    ps.setString(2, hashedPassword);
                    ps.setString(3, name);
                    ps.setString(4, phone);
                    userOk = ps.executeUpdate() > 0;
                } catch (Exception ignored) {}
                success = patientOk && userOk;
            }

            if (success) {
                String targetDash = "dashboard.html";
                if ("doctor".equals(role)) targetDash = "doctor-dashboard.html";
                else if ("nurse".equals(role)) targetDash = "nurse-dashboard.html";
                else if ("technician".equals(role)) targetDash = "lab-dashboard.html";
                else if ("pharmacy".equals(role)) targetDash = "pharmacy-dashboard.html";
                exchange.getResponseHeaders().add("Set-Cookie", sessionCookie(createSession(email, role, name, assignedId), role));
                String json = String.format(
                    "{\"success\":true,\"role\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"age\":\"%d\",\"gender\":\"%s\",\"assignedId\":\"%s\",\"patientId\":\"%s\",\"doctorId\":\"%s\",\"targetDashboard\":\"%s\",\"message\":\"Registration successful! Registered as %s.\"}",
                    escape(role), escape(name), escape(email), escape(phone), age, escape(gender), escape(assignedId),
                    escape("patient".equals(role) ? assignedId : ""), escape("doctor".equals(role) ? assignedId : ""), escape(targetDash), escape(role));
                send(exchange, 200, "application/json", json);
            } else {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Failed to save registration record to the server database.\"}");
            }
        }
    }

    // GET /api/doctors -> Returns dynamically loaded doctors from Database
    static class DoctorsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            boolean onlineOnly = query != null && (query.contains("onlineOnly=true") || query.contains("availableOnly=true"));

            List<Doctor> docs = onlineOnly ? doctorDAO.getOnlineAvailableDoctors() : doctorDAO.getAllDoctors();

            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < docs.size(); i++) {
                Doctor d = docs.get(i);
                sb.append(String.format(
                        "{\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"phoneNumber\":\"%s\",\"age\":%d,\"gender\":\"%s\",\"department\":\"%s\",\"category\":\"%s\",\"specialization\":\"%s\",\"qualification\":\"%s\",\"consultationFee\":%.2f,\"consultationFees\":%.2f,\"workingDays\":\"%s\",\"availableDays\":\"%s\",\"workingHours\":\"%s\",\"availableTime\":\"%s\",\"status\":\"%s\",\"availableStatus\":\"%s\",\"acceptAppointments\":\"%s\",\"appointmentAvailable\":%b}",
                        escape(d.getDoctorId()), escape(d.getName()), escape(d.getName()), escape(d.getEmail()),
                        escape(d.getPhone()), escape(d.getPhone()), d.getAge(), escape(d.getGender()),
                        escape(d.getCategory()), escape(d.getCategory()), escape(d.getCategory()), escape(d.getQualification()),
                        d.getConsultationFees(), d.getConsultationFees(), escape(d.getWorkingDays()), escape(d.getWorkingDays()),
                        escape(d.getWorkingHours()), escape(d.getWorkingHours()),
                        escape(d.getAvailableStatus()), escape(d.getAvailableStatus()), escape(d.getAcceptAppointments()), d.isAppointmentAvailable()));
                if (i < docs.size() - 1)
                    sb.append(",");
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/nurses -> Returns active nurses from the database
    static class NursesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<com.hospital.model.Nurse> nurses = nurseDAO.getAllNurses();
            StringBuilder sb = new StringBuilder("[");
            int count = 0;
            for (com.hospital.model.Nurse n : nurses) {
                String status = n.getStatus() != null ? n.getStatus() : "Active";
                if (!"active".equalsIgnoreCase(status)) continue;
                if (count > 0) sb.append(",");
                sb.append("{\"nurseId\":\"").append(escape(n.getNurseId()))
                  .append("\",\"name\":\"").append(escape(n.getName()))
                  .append("\",\"fullName\":\"").append(escape(n.getFullName()))
                  .append("\",\"department\":\"").append(escape(n.getDepartment()))
                  .append("\",\"shift\":\"").append(escape(n.getShift()))
                  .append("\",\"status\":\"").append(escape(status)).append("\"}");
                count++;
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/admin/pharmacy-staff
    static class AdminPharmacyStaffHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            List<PharmacyStaff> staffList = pharmacyStaffDAO.getAllStaff();
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < staffList.size(); i++) {
                PharmacyStaff s = staffList.get(i);
                sb.append(String.format(
                    "{\"staffId\":\"%s\",\"name\":\"%s\",\"phone\":\"%s\",\"age\":%d,\"gender\":\"%s\",\"email\":\"%s\",\"qualification\":\"%s\",\"createdAt\":\"%s\"}",
                    escape(s.getStaffId()), escape(s.getName()), escape(s.getPhone()), s.getAge(), escape(s.getGender()), escape(s.getEmail()), escape(s.getQualification()), escape(s.getCreatedAt())));
                if (i < staffList.size() - 1) sb.append(",");
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/admin/lab-technicians
    static class AdminLabTechniciansHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            List<LabTechnician> techList = labTechnicianDAO.getAllTechnicians();
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < techList.size(); i++) {
                LabTechnician t = techList.get(i);
                sb.append(String.format(
                    "{\"technicianId\":\"%s\",\"name\":\"%s\",\"phone\":\"%s\",\"age\":%d,\"gender\":\"%s\",\"email\":\"%s\",\"qualification\":\"%s\",\"createdAt\":\"%s\"}",
                    escape(t.getTechnicianId()), escape(t.getName()), escape(t.getPhone()), t.getAge(), escape(t.getGender()), escape(t.getEmail()), escape(t.getQualification()), escape(t.getCreatedAt())));
                if (i < techList.size() - 1) sb.append(",");
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // POST /api/doctor/update
    static class UpdateDoctorHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            String docId = fields.getOrDefault("doctorId", fields.getOrDefault("doctor_id", "")).trim();
            String email = fields.getOrDefault("email", "").trim();
            Doctor doc = doctorDAO.getDoctorByIdOrEmail(docId.isEmpty() ? email : docId);
            if (doc == null) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Doctor not found\"}");
                return;
            }

            if (fields.containsKey("name")) doc.setName(fields.get("name"));
            if (fields.containsKey("phone")) doc.setPhone(fields.get("phone"));
            if (fields.containsKey("age")) try { doc.setAge(Integer.parseInt(fields.get("age"))); } catch(Exception ignored){}
            if (fields.containsKey("gender")) doc.setGender(fields.get("gender"));
            if (fields.containsKey("qualification")) doc.setQualification(fields.get("qualification"));
            if (fields.containsKey("category")) doc.setCategory(fields.get("category"));
            if (fields.containsKey("consultationFees")) try { doc.setConsultationFees(Double.parseDouble(fields.get("consultationFees"))); } catch(Exception ignored){}
            if (fields.containsKey("consultationFee")) try { doc.setConsultationFees(Double.parseDouble(fields.get("consultationFee"))); } catch(Exception ignored){}
            if (fields.containsKey("workingDays")) doc.setWorkingDays(fields.get("workingDays"));
            if (fields.containsKey("workingHours")) doc.setWorkingHours(fields.get("workingHours"));
            if (fields.containsKey("status")) doc.setAvailableStatus(fields.get("status"));
            if (fields.containsKey("acceptAppointments")) doc.setAcceptAppointments(fields.get("acceptAppointments"));

            boolean ok = doctorDAO.updateDoctorDetails(doc);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"Doctor details updated successfully\"}", ok));
        }
    }

    // POST /api/doctor/delete
    static class DeleteDoctorHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String docId = fields.getOrDefault("doctorId", fields.getOrDefault("doctor_id", "")).trim();
            boolean ok = doctorDAO.deleteDoctor(docId);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"Doctor deleted/deactivated\"}", ok));
        }
    }

    // POST /api/doctor/toggle-availability
    static class ToggleAvailabilityHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            String doctorId = fields.getOrDefault("doctorId", "").trim();
            String email = fields.getOrDefault("email", "").trim();
            if (doctorId.isEmpty()) {
                doctorId = email;
            }
            if (email.isEmpty()) {
                email = doctorId;
            }
            String status = fields.getOrDefault("status", "Offline").trim();
            String acceptAppointments = fields.getOrDefault("acceptAppointments", "No").trim();

            boolean ok = doctorDAO.updateAvailability(doctorId, email, status, acceptAppointments);
            String json = String.format("{\"success\":%b,\"status\":\"%s\",\"acceptAppointments\":\"%s\"}", ok,
                    escape(status), escape(acceptAppointments));
            send(exchange, 200, "application/json", json);
        }
    }

    // GET & POST /api/appointments
    static class AppointmentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo apptSession = getSession(exchange);
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=")
                        ? query.split("patientId=")[1].split("&")[0]
                        : "";
                String doctorId = query != null && query.contains("doctorId=")
                        ? query.split("doctorId=")[1].split("&")[0]
                        : "";
                if (isPatient(apptSession)) {
                    patientId = ownPatientId(apptSession);
                    doctorId = "";
                }

                List<Appointment> list;
                if (!patientId.isEmpty()) {
                    list = appointmentDAO.getAppointmentsByPatient(patientId);
                } else if (!doctorId.isEmpty()) {
                    list = appointmentDAO.getAppointmentsByDoctor(doctorId);
                } else {
                    list = appointmentDAO.getAllAppointments();
                }

                send(exchange, 200, "application/json", formatAppointmentsJsonList(list));
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                String apptId = fields.getOrDefault("appointmentId", "TK-" + (100000 + new Random().nextInt(900000)));
                String pId = fields.getOrDefault("patientId", "");
                if (isPatient(apptSession)) {
                    pId = ownPatientId(apptSession);
                    if (pId.isEmpty()) {
                        send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"Patient account has no linked patient ID.\"}");
                        return;
                    }
                }
                String pName = fields.getOrDefault("patientName", fields.getOrDefault("patient", ""));
                if ((pName.isEmpty() || "Patient".equalsIgnoreCase(pName)) && !pId.isEmpty()) {
                    try {
                        com.hospital.model.Patient pt = patientDAO.getPatientById(pId);
                        if (pt != null && pt.getName() != null && !pt.getName().isEmpty()) {
                            pName = pt.getName();
                        }
                    } catch(Exception ignored){}
                }
                if (pName.isEmpty()) pName = "Patient";
                String docId = fields.getOrDefault("doctorId", "");
                String dName = fields.getOrDefault("doctorName", "");
                if (dName.isEmpty() && !docId.isEmpty()) {
                    try {
                        com.hospital.model.Doctor d = doctorDAO.getDoctorByIdOrEmail(docId);
                        if (d != null && d.getName() != null) dName = d.getName();
                    } catch (Exception ignored) {}
                }
                if (dName.isEmpty() || dName.contains("Attending") || dName.equalsIgnoreCase("Doctor")) dName = "Doctor";
                String dept = fields.getOrDefault("department", "General Medicine");
                String date = fields.getOrDefault("appointmentDate", fields.getOrDefault("date", "Today"));
                String time = fields.getOrDefault("appointmentTime", fields.getOrDefault("time", "10:00 AM"));
                String consultationType = fields.getOrDefault("consultationType", "Online Consultation");
                String reqStatus = fields.getOrDefault("status", "Confirmed");
                String reqPaymentStatus = fields.getOrDefault("paymentStatus", "Paid");
                if (isPatient(apptSession)) {
                    // Patients cannot approve their own booking or mark it paid.
                    reqStatus = "Pending Approval";
                    reqPaymentStatus = "Unpaid";
                }

                String targetDoctorRef = !docId.isEmpty() ? docId : dName;
                if (appointmentDAO.isSlotBooked(targetDoctorRef, date, time, apptId)) {
                    send(exchange, 409, "application/json", "{\"success\":false,\"error\":\"The selected time slot is already booked for this doctor. Please choose another time slot.\"}");
                    return;
                }

                String apptType = fields.getOrDefault("appointmentType", fields.getOrDefault("type", ""));
                if (apptType.isEmpty()) {
                    apptType = ("Walk-in".equalsIgnoreCase(consultationType) || "Walk-in".equalsIgnoreCase(fields.get("source"))) ? "Walk-in" : "Online Booking";
                }

                String lowerPay = reqPaymentStatus.toLowerCase();
                if (lowerPay.contains("offline") || lowerPay.contains("pending") || lowerPay.contains("unpaid") || lowerPay.contains("desk")) {
                    reqPaymentStatus = "Unpaid";
                    if (!reqStatus.toLowerCase().contains("pending")) {
                        reqStatus = "Pending Approval";
                    }
                }

                Appointment appt = new Appointment(apptId, pId, pName, docId, dName, dept, date, time, reqStatus, reqPaymentStatus, apptType);
                boolean ok = appointmentDAO.createAppointment(appt);

                String reqNurseId = fields.getOrDefault("nurseId", "").trim();
                String reqNurseName = fields.getOrDefault("nurseName", "").trim();
                Map<String, String> nurseAssign = nurseDAO.assignNurseToAppointment(apptId, pId, docId, dName, dept, date, time, reqNurseId, reqNurseName);
                String assignedNurseId = nurseAssign.getOrDefault("nurseId", "");
                String assignedNurseName = nurseAssign.getOrDefault("nurseName", "");

                String meetingId = "MTG-" + (100000 + new Random().nextInt(900000));
                String meetingRoom = "Niramaya-Room-" + meetingId.substring(4);
                String meetingLink = "/telemedicine.html?meetingId=" + meetingId;
                String token = "TOK-" + (100000 + new Random().nextInt(900000));
                String pwd = String.format("%04d", new Random().nextInt(10000));

                String nowFormatted = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
                String schedStart = formatScheduledTime(date, time, 0);
                String schedEnd = formatScheduledTime(date, time, 30);

                OnlineConsultation c = new OnlineConsultation(
                        "CNS-" + (100000 + new Random().nextInt(900000)),
                        apptId, pId, docId, dName, dept,
                        meetingId, meetingRoom, meetingLink, token, pwd,
                        consultationType, "Scheduled", date, time, "", "", 0,
                        nowFormatted);
                c.setScheduledStart(schedStart);
                c.setScheduledEnd(schedEnd);
                onlineConsultationDAO.createConsultation(c);

                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"appointmentId\":\"%s\",\"paymentStatus\":\"%s\",\"status\":\"%s\",\"meetingId\":\"%s\",\"meetingRoom\":\"%s\",\"meetingLink\":\"%s\",\"appointmentToken\":\"%s\",\"meetingPassword\":\"%s\",\"consultationType\":\"%s\",\"meetingStatus\":\"Scheduled\",\"scheduledStart\":\"%s\",\"scheduledEnd\":\"%s\",\"assignedNurseId\":\"%s\",\"assignedNurseName\":\"%s\"}",
                        ok, escape(apptId), escape(reqPaymentStatus), escape(reqStatus), escape(meetingId), escape(meetingRoom), escape(meetingLink), escape(token),
                        escape(pwd), escape(consultationType), escape(schedStart), escape(schedEnd),
                        escape(assignedNurseId), escape(assignedNurseName)));
            }
        }
    }

    // POST /api/appointment/approve
    static class ApproveAppointmentHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String apptId = fields.getOrDefault("appointmentId", "").trim();
            String doctorId = fields.getOrDefault("doctorId", "DOC10084").trim();

            if (apptId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Appointment ID is required\"}");
                return;
            }

            boolean ok = appointmentDAO.approveAppointment(apptId, doctorId);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Appointment " + escape(apptId) + " accepted and approved by Doctor successfully." : "Failed to approve appointment."));
        }
    }

    // POST /api/appointment/cancel
    static class CancelAppointmentHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String apptId = fields.getOrDefault("appointmentId", "").trim();
            String cancelledBy = fields.getOrDefault("cancelledBy", "User").trim();
            String reason = fields.getOrDefault("reason", "").trim();

            if (apptId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Appointment ID is required\"}");
                return;
            }
            SessionInfo cancelSession = getSession(exchange);
            if (isPatient(cancelSession) && !appointmentBelongsToPatient(apptId, ownPatientId(cancelSession))) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only cancel your own appointments.\"}");
                return;
            }

            boolean ok = appointmentDAO.cancelAppointment(apptId, cancelledBy, reason);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Appointment " + escape(apptId) + " successfully cancelled." : "Failed to cancel appointment."));
        }
    }

    // POST /api/appointment/status
    static class UpdateAppointmentStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String apptId = fields.getOrDefault("appointmentId", "").trim();
            String status = fields.getOrDefault("status", "Confirmed").trim();

            if (apptId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Appointment ID is required\"}");
                return;
            }

            boolean ok = appointmentDAO.updateAppointmentStatus(apptId, status);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"Appointment status updated to %s\"}", ok, escape(status)));
        }
    }

    // POST /api/contact/submit
    static class ContactSubmitHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            String name = fields.getOrDefault("name", "").trim();
            String email = fields.getOrDefault("email", "").trim();
            String phone = fields.getOrDefault("phone", "").trim();
            String subject = fields.getOrDefault("subject", "General Inquiry").trim();
            String message = fields.getOrDefault("message", "").trim();

            if (name.isEmpty() || email.isEmpty() || message.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Name, Email, and Message are required!\"}");
                return;
            }

            String queryId = "INQ-" + (100000 + new Random().nextInt(900000));
            String nowStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());

            ContactQuery q = new ContactQuery(queryId, name, email, phone, subject, message, "Open", nowStr);
            boolean ok = contactDAO.createContactQuery(q);

            send(exchange, 200, "application/json", String.format(
                    "{\"success\":%b,\"queryId\":\"%s\",\"message\":\"Thank you %s! Your inquiry has been submitted (ID: %s). Our hospital team will contact you shortly.\"}",
                    ok, escape(queryId), escape(name), escape(queryId)));
        }
    }

    // GET & POST /api/admin/contact-queries
    static class AdminContactQueriesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<ContactQuery> list = contactDAO.getAllContactQueries();
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    ContactQuery q = list.get(i);
                    sb.append(String.format(
                            "{\"queryId\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"subject\":\"%s\",\"message\":\"%s\",\"status\":\"%s\",\"createdAt\":\"%s\"}",
                            escape(q.getQueryId()), escape(q.getName()), escape(q.getEmail()), escape(q.getPhone()),
                            escape(q.getSubject()), escape(q.getMessage()), escape(q.getStatus()), escape(q.getCreatedAt())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                String queryId = fields.getOrDefault("queryId", "").trim();
                String action = fields.getOrDefault("action", "updateStatus").trim();
                String status = fields.getOrDefault("status", "Resolved").trim();

                boolean ok = false;
                if ("delete".equalsIgnoreCase(action)) {
                    ok = contactDAO.deleteQuery(queryId);
                } else {
                    ok = contactDAO.updateStatus(queryId, status);
                }
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"Query updated successfully\"}", ok));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    // GET /api/admin/export-data?type=appointments|patients|doctors|billing|inquiries
    static class AdminExportDataHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            String type = "appointments";
            if (query != null && query.contains("type=")) {
                type = query.split("type=")[1].split("&")[0];
            }

            StringBuilder csv = new StringBuilder();
            String filename = type + "_export_" + System.currentTimeMillis() + ".csv";

            if ("appointments".equalsIgnoreCase(type)) {
                csv.append("Appointment ID,Patient ID,Doctor Name,Department,Date,Time,Status,Payment Status\n");
                List<Appointment> list = appointmentDAO.getAllAppointments();
                for (Appointment a : list) {
                    csv.append(String.format("\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\"\n",
                            safeCsv(a.getAppointmentId()), safeCsv(a.getPatientId()), safeCsv(a.getDoctorName()),
                            safeCsv(a.getDepartment()), safeCsv(a.getAppointmentDate()), safeCsv(a.getAppointmentTime()),
                            safeCsv(a.getStatus()), safeCsv(a.getPaymentStatus())));
                }
            } else if ("patients".equalsIgnoreCase(type)) {
                csv.append("Patient ID,Full Name,Age,Gender,Phone,Email,Blood Group\n");
                List<Patient> list = patientDAO.getAllPatients();
                for (Patient p : list) {
                    csv.append(String.format("\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\"\n",
                            safeCsv(p.getPatientId()), safeCsv(p.getName()), p.getAge(),
                            safeCsv(p.getGender()), safeCsv(p.getPhone()), safeCsv(p.getEmail()), safeCsv(p.getBloodGroup())));
                }
            } else if ("doctors".equalsIgnoreCase(type)) {
                csv.append("Doctor ID,Name,Specialization,Department,Phone,Email,Consultation Fee,Status\n");
                List<Doctor> list = doctorDAO.getAllDoctors();
                for (Doctor d : list) {
                    csv.append(String.format("\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%.2f\",\"%s\"\n",
                            safeCsv(d.getDoctorId()), safeCsv(d.getName()), safeCsv(d.getSpecialization()),
                            safeCsv(d.getDepartment()), safeCsv(d.getPhone()), safeCsv(d.getEmail()),
                            d.getConsultationFees(), safeCsv(d.getStatus())));
                }
            } else if ("inquiries".equalsIgnoreCase(type)) {
                csv.append("Query ID,Name,Email,Phone,Subject,Message,Status,Date\n");
                List<ContactQuery> list = contactDAO.getAllContactQueries();
                for (ContactQuery q : list) {
                    csv.append(String.format("\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\",\"%s\"\n",
                            safeCsv(q.getQueryId()), safeCsv(q.getName()), safeCsv(q.getEmail()),
                            safeCsv(q.getPhone()), safeCsv(q.getSubject()), safeCsv(q.getMessage()),
                            safeCsv(q.getStatus()), safeCsv(q.getCreatedAt())));
                }
            } else {
                csv.append("Bill ID,Patient ID,Bill Type,Total Amount,Paid Amount,Status,Payment Method,Date\n");
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement("SELECT * FROM billing ORDER BY created_at DESC");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        csv.append(String.format("\"%s\",\"%s\",\"%s\",\"%.2f\",\"%.2f\",\"%s\",\"%s\",\"%s\"\n",
                                safeCsv(rs.getString("bill_id")), safeCsv(rs.getString("patient_id")),
                                safeCsv(rs.getString("bill_type")), rs.getDouble("total_amount"),
                                rs.getDouble("paid_amount"), safeCsv(rs.getString("payment_status")),
                                safeCsv(rs.getString("payment_method")), safeCsv(rs.getString("created_at"))));
                    }
                } catch (Exception ignored) {}
            }

            exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=UTF-8");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + filename + "\"");
            byte[] bytes = csv.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private String safeCsv(String val) {
            if (val == null) return "";
            return val.replace("\"", "\"\"");
        }
    }


    private static String getLabTestFee(String testName) {
        if (testName == null) return "₹1,200.00";
        String t = testName.toLowerCase();
        if (t.contains("blood count") || t.contains("cbc")) return "₹450.00";
        if (t.contains("lipid")) return "₹750.00";
        if (t.contains("liver") || t.contains("lft")) return "₹850.00";
        if (t.contains("kidney") || t.contains("kft")) return "₹750.00";
        if (t.contains("thyroid")) return "₹600.00";
        if (t.contains("sugar") || t.contains("glucose") || t.contains("hba1c")) return "₹250.00";
        if (t.contains("urine")) return "₹300.00";
        if (t.contains("x-ray") || t.contains("xray")) return "₹500.00";
        if (t.contains("ecg") || t.contains("electrocardiogram")) return "₹400.00";
        return "₹1,200.00";
    }

    // GET /api/admin/counter-payments
    static class AdminCounterPaymentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<Appointment> list = appointmentDAO.getUnpaidAppointments();
            List<LabBooking> labList = labBookingDAO.getUnpaidLabBookings();
            List<PharmacyOrder> pharmList = pharmacyOrderDAO.getUnpaidOrders();

            StringBuilder sb = new StringBuilder("[");
            boolean first = true;

            // 1. Unpaid Appointments
            for (Appointment a : list) {
                if (!first) sb.append(",");
                first = false;
                String pName = a.getPatientName();
                if (pName == null || pName.trim().isEmpty() || "Patient".equalsIgnoreCase(pName) || pName.toLowerCase().startsWith("patient pt")) {
                    try {
                        com.hospital.model.Patient pt = patientDAO.getPatientById(a.getPatientId());
                        if (pt != null && pt.getName() != null && !pt.getName().isEmpty()) {
                            pName = pt.getName();
                        }
                    } catch (Exception ignored) {}
                }
                if (pName == null || pName.trim().isEmpty()) pName = "Patient";

                String docName = a.getDoctorName();
                if (docName == null || docName.trim().isEmpty() || docName.contains("Attending") || docName.contains("Consulting")) {
                    if (a.getDoctorId() != null && !a.getDoctorId().isEmpty()) {
                        try {
                            com.hospital.model.Doctor d = doctorDAO.getDoctorById(a.getDoctorId());
                            if (d != null && d.getName() != null && !d.getName().isEmpty()) {
                                docName = d.getName();
                            }
                        } catch (Exception ignored) {}
                    }
                }
                if (docName == null || docName.trim().isEmpty()) docName = "Dr. Srivatsan (MD)";
                String dept = a.getDepartment() != null && !a.getDepartment().isEmpty() ? a.getDepartment() : "Doctor Consultation";
                sb.append(String.format(
                        "{\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"%s\",\"date\":\"%s\",\"time\":\"%s\",\"status\":\"%s\",\"paymentStatus\":\"%s\",\"fee\":\"₹800.00\"}",
                        escape(a.getAppointmentId()), escape(a.getPatientId()), escape(pName), escape(a.getDoctorId()),
                        escape(docName), escape(dept), escape(a.getAppointmentDate()),
                        escape(a.getAppointmentTime()), escape(a.getStatus()), escape(a.getPaymentStatus())));
            }

            // 2. Unpaid Lab Bookings
            for (LabBooking b : labList) {
                if (!first) sb.append(",");
                first = false;
                String pName = b.getPatientName() != null && !b.getPatientName().isEmpty() ? b.getPatientName() : "Patient " + b.getPatientId();
                String docName = b.getDoctorName() != null && !b.getDoctorName().isEmpty() ? b.getDoctorName() : "Pathology Lab";
                String testName = b.getTestName() != null && !b.getTestName().isEmpty() ? b.getTestName() : "Diagnostic Test";
                String price = getLabTestFee(testName);
                sb.append(String.format(
                        "{\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"Laboratory: %s\",\"date\":\"%s\",\"time\":\"%s\",\"status\":\"%s\",\"paymentStatus\":\"%s\",\"fee\":\"%s\"}",
                        escape(b.getBookingId()), escape(b.getPatientId()), escape(pName), escape(b.getDoctorId()),
                        escape(docName), escape(testName), escape(b.getBookingDate()),
                        escape(b.getBookingTime()), escape(b.getStatus()), escape(b.getPaymentStatus()), escape(price)));
            }

            // 3. Unpaid Pharmacy Orders
            for (PharmacyOrder o : pharmList) {
                if (!first) sb.append(",");
                first = false;
                String pName = "Patient";
                if (o.getPatientId() != null) {
                    try {
                        com.hospital.model.Patient p = patientDAO.getPatientById(o.getPatientId());
                        if (p != null && p.getName() != null && !p.getName().isEmpty()) {
                            pName = p.getName();
                        } else {
                            pName = o.getPatientId();
                        }
                    } catch (Exception ignored) {
                        pName = o.getPatientId();
                    }
                }
                String docName = o.getDoctorId() != null && !o.getDoctorId().isEmpty() ? o.getDoctorId() : "Pharmacy Desk";
                String dateStr = o.getOrderDate() != null && o.getOrderDate().length() >= 10 ? o.getOrderDate().substring(0, 10) : (o.getOrderDate() != null ? o.getOrderDate() : "");
                String timeStr = o.getOrderDate() != null && o.getOrderDate().length() > 11 ? o.getOrderDate().substring(11) : "";
                String fee = String.format("₹%.2f", o.getTotalAmount() > 0 ? o.getTotalAmount() : 350.0);
                sb.append(String.format(
                        "{\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"Pharmacy Prescription\",\"date\":\"%s\",\"time\":\"%s\",\"status\":\"%s\",\"paymentStatus\":\"%s\",\"fee\":\"%s\"}",
                        escape(o.getOrderId()), escape(o.getPatientId()), escape(pName), escape(o.getDoctorId()),
                        escape(docName), escape(dateStr), escape(timeStr),
                        escape(o.getOrderStatus()), escape(o.getPaymentStatus()), escape(fee)));
            }

            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // POST /api/admin/mark-appointment-paid
    static class AdminMarkAppointmentPaidHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String apptId = fields.getOrDefault("appointmentId", fields.getOrDefault("token", ""));
            String paymentMode = fields.getOrDefault("paymentMode", "Counter Cash/UPI");

            if (apptId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Missing appointmentId\"}");
                return;
            }

            boolean ok = false;
            if (apptId.startsWith("LAB-")) {
                ok = labBookingDAO.updatePaymentStatusAndMethod(apptId, "Paid", paymentMode);
                String payId = "PAY-" + (100000 + new Random().nextInt(900000));
                String txnId = "COUNTER-" + System.currentTimeMillis();
                LabBooking lb = labBookingDAO.getBookingById(apptId);
                double amt = 1200.0;
                String pId = "PT100842";
                if (lb != null) {
                    pId = lb.getPatientId();
                    try {
                        String pr = getLabTestFee(lb.getTestName()).replaceAll("[^0-9.]", "");
                        if (!pr.isEmpty()) amt = Double.parseDouble(pr);
                    } catch (Exception ignored) {}
                }
                labPaymentDAO.createPayment(new com.hospital.model.LabPayment(payId, apptId, pId, amt, paymentMode, txnId, "Success", new Date().toString()));
            } else if (apptId.startsWith("ORD-") || apptId.startsWith("PHA-")) {
                String txnId = "COUNTER-" + System.currentTimeMillis();
                ok = pharmacyOrderDAO.updatePayment(apptId, paymentMode, txnId, "Paid");
                pharmacyOrderDAO.updateOrderStatus(apptId, "Payment Completed");
                try {
                    PharmacyOrder ord = pharmacyOrderDAO.getOrderById(apptId);
                    if (ord != null) {
                        List<PharmacyOrderItem> items = pharmacyOrderDAO.getOrderItems(apptId);
                        String pName = "Patient";
                        try {
                            com.hospital.model.Patient p = patientDAO.getPatientById(ord.getPatientId());
                            if (p != null && p.getName() != null) pName = p.getName();
                        } catch (Exception ignored) {}
                        com.hospital.service.PDFGenerator.generatePharmacyInvoicePDF(ord, items, pName, "Consulting Doctor");
                    }
                } catch (Exception ignored) {}
            } else {
                ok = appointmentDAO.markAppointmentPaidAtCounter(apptId, paymentMode);
            }

            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"appointmentId\":\"%s\",\"paymentStatus\":\"Paid\",\"status\":\"Confirmed\"}", ok, escape(apptId)));
        }
    }

    // GET & POST /api/patients
    static class PatientsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String search = "";
                String id = "";
                if (query != null) {
                    for (String param : query.split("&")) {
                        String[] pair = param.split("=", 2);
                        if (pair.length == 2) {
                            if ("search".equalsIgnoreCase(pair[0])) {
                                search = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                            } else if ("id".equalsIgnoreCase(pair[0])) {
                                id = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                            }
                        }
                    }
                }

                List<com.hospital.model.Patient> list;
                if (!id.isEmpty()) {
                    com.hospital.model.Patient p = patientDAO.getPatientById(id);
                    list = new ArrayList<>();
                    if (p != null) list.add(p);
                } else if (!search.isEmpty()) {
                    list = patientDAO.searchPatients(search);
                } else {
                    list = patientDAO.getAllPatients();
                }

                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    com.hospital.model.Patient p = list.get(i);
                    sb.append(String.format(
                            "{\"patientId\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"age\":%d,\"gender\":\"%s\",\"bloodGroup\":\"%s\"}",
                            escape(p.getPatientId()), escape(p.getName()), escape(p.getEmail()), escape(p.getPhone()),
                            p.getAge(), escape(p.getGender()), escape(p.getBloodGroup())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                String pId = fields.getOrDefault("patientId", "").trim();
                if (pId.isEmpty()) {
                    pId = "PT" + (100000 + new Random().nextInt(900000));
                }
                String name = fields.getOrDefault("name", "Walk-in Patient").trim();
                String email = fields.getOrDefault("email", pId.toLowerCase() + "@niramaya.health").trim();
                String phone = fields.getOrDefault("phone", "+91 98765 00000").trim();
                int age = 30;
                try {
                    age = Integer.parseInt(fields.getOrDefault("age", "30").trim());
                } catch (Exception ignored) {}
                String gender = fields.getOrDefault("gender", "Other").trim();
                String blood = fields.getOrDefault("bloodGroup", "B+").trim();

                com.hospital.model.Patient p = new com.hospital.model.Patient(pId, name, email, phone, age, gender, blood);
                boolean ok = patientDAO.createPatient(p);

                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"patientId\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"age\":%d,\"gender\":\"%s\",\"bloodGroup\":\"%s\"}",
                        ok, escape(pId), escape(name), escape(email), escape(phone), age, escape(gender), escape(blood)));
            }
        }
    }

    // GET /api/doctor/availability?date=YYYY-MM-DD
    static class DoctorAvailabilityHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            String reqDate = "";
            if (query != null && query.contains("date=")) {
                reqDate = query.split("date=")[1].split("&")[0];
            }
            if (reqDate.isEmpty()) {
                reqDate = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
            }

            LocalDate parsedDate;
            try {
                parsedDate = LocalDate.parse(reqDate);
            } catch (Exception e) {
                parsedDate = LocalDate.now();
                reqDate = parsedDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
            }

            DayOfWeek dow = parsedDate.getDayOfWeek();
            List<Doctor> allDocs = doctorDAO.getAllDoctors();
            List<Appointment> allAppts = appointmentDAO.getAllAppointments();

            StringBuilder sb = new StringBuilder("[");
            int count = 0;
            for (Doctor doc : allDocs) {
                // Offline doctors must not show in the receptionist dashboard
                if (!doctorDAO.isDoctorOnline(doc)) continue;
                boolean worksToday = isDoctorScheduledOnDay(doc.getWorkingDays(), dow);
                boolean isAvailable = worksToday;

                List<String> generatedSlots = generateSlotsForHours(doc.getWorkingHours());

                List<String> bookedSlots = new ArrayList<>();
                for (Appointment a : allAppts) {
                    if (a.getStatus() != null && a.getStatus().toLowerCase().contains("cancel")) continue;
                    boolean sameDoc = (doc.getDoctorId() != null && doc.getDoctorId().equalsIgnoreCase(a.getDoctorId()))
                            || (doc.getName() != null && doc.getName().equalsIgnoreCase(a.getDoctorName()));
                    boolean sameDate = isSameDate(a.getAppointmentDate(), reqDate, parsedDate);
                    if (sameDoc && sameDate) {
                        String slotTime = normalizeSlotTime(a.getAppointmentTime());
                        if (slotTime != null && !slotTime.isEmpty() && !bookedSlots.contains(slotTime)) {
                            bookedSlots.add(slotTime);
                        }
                    }
                }

                List<String> remainingSlots = new ArrayList<>();
                if (isAvailable) {
                    for (String slot : generatedSlots) {
                        if (!bookedSlots.contains(slot)) {
                            remainingSlots.add(slot);
                        }
                    }
                }

                if (count > 0) sb.append(",");
                sb.append("{");
                sb.append("\"doctorId\":\"").append(escape(doc.getDoctorId())).append("\",");
                sb.append("\"doctorName\":\"").append(escape(doc.getName())).append("\",");
                sb.append("\"specialization\":\"").append(escape(doc.getCategory())).append("\",");
                sb.append("\"qualification\":\"").append(escape(doc.getQualification())).append("\",");
                sb.append("\"consultationFee\":").append(doc.getConsultationFees()).append(",");
                sb.append("\"workingDays\":\"").append(escape(doc.getWorkingDays())).append("\",");
                sb.append("\"workingHours\":\"").append(escape(doc.getWorkingHours())).append("\",");
                sb.append("\"availableStatus\":\"").append(escape(doc.getAvailableStatus())).append("\",");
                sb.append("\"isAvailableOnDate\":").append(isAvailable).append(",");
                sb.append("\"totalSlots\":").append(generatedSlots.size()).append(",");
                sb.append("\"remainingSlotsCount\":").append(remainingSlots.size()).append(",");
                sb.append("\"bookedSlots\":[");
                for (int b = 0; b < bookedSlots.size(); b++) {
                    sb.append("\"").append(escape(bookedSlots.get(b))).append("\"");
                    if (b < bookedSlots.size() - 1) sb.append(",");
                }
                sb.append("],");
                sb.append("\"availableSlots\":[");
                for (int a = 0; a < remainingSlots.size(); a++) {
                    sb.append("\"").append(escape(remainingSlots.get(a))).append("\"");
                    if (a < remainingSlots.size() - 1) sb.append(",");
                }
                sb.append("]");
                sb.append("}");
                count++;
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    private static boolean isDoctorScheduledOnDay(String workingDays, DayOfWeek dow) {
        if (workingDays == null || workingDays.trim().isEmpty()) return dow != DayOfWeek.SUNDAY;
        String s = workingDays.toLowerCase();
        if (s.contains("sun") || s.contains("all") || s.contains("daily") || s.contains("every") || s.contains("7 days")) return true;
        if (s.contains("mon - sat") || s.contains("mon-sat") || s.contains("monday - saturday")) {
            return dow != DayOfWeek.SUNDAY;
        }
        if (s.contains("mon - fri") || s.contains("mon-fri") || s.contains("monday - friday")) {
            return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
        }
        switch (dow) {
            case MONDAY: return s.contains("mon");
            case TUESDAY: return s.contains("tue");
            case WEDNESDAY: return s.contains("wed");
            case THURSDAY: return s.contains("thu");
            case FRIDAY: return s.contains("fri");
            case SATURDAY: return s.contains("sat");
            case SUNDAY: return s.contains("sun");
            default: return true;
        }
    }

    private static List<String> generateSlotsForHours(String workingHours) {
        List<String> defaultSlots = Arrays.asList(
            "09:00 AM", "09:30 AM", "10:00 AM", "10:30 AM", "11:00 AM", "11:30 AM",
            "12:00 PM", "12:30 PM", "02:00 PM", "02:30 PM", "03:00 PM", "03:30 PM",
            "04:00 PM", "04:30 PM"
        );
        if (workingHours == null || workingHours.trim().isEmpty()) return defaultSlots;
        try {
            String[] parts = workingHours.split("-");
            if (parts.length != 2) return defaultSlots;
            String startStr = parts[0].trim();
            String endStr = parts[1].trim();
            SimpleDateFormat sdf = new SimpleDateFormat("hh:mm a", Locale.ENGLISH);
            Date startDate = sdf.parse(startStr);
            Date endDate = sdf.parse(endStr);
            if (startDate == null || endDate == null || !endDate.after(startDate)) return defaultSlots;

            List<String> slots = new ArrayList<>();
            Calendar cal = Calendar.getInstance();
            cal.setTime(startDate);
            Calendar endCal = Calendar.getInstance();
            endCal.setTime(endDate);

            while (cal.before(endCal)) {
                slots.add(sdf.format(cal.getTime()).toUpperCase());
                cal.add(Calendar.MINUTE, 30);
            }
            return slots.isEmpty() ? defaultSlots : slots;
        } catch (Exception e) {
            return defaultSlots;
        }
    }

    private static boolean isSameDate(String apptDate, String reqDate, LocalDate targetDate) {
        if (apptDate == null) return false;
        String clean = apptDate.trim();
        if (clean.equalsIgnoreCase(reqDate)) return true;
        if ("Today".equalsIgnoreCase(clean)) {
            String todayStr = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
            return reqDate.equalsIgnoreCase(todayStr);
        }
        return false;
    }

    private static String normalizeSlotTime(String time) {
        if (time == null || time.trim().isEmpty()) return "";
        try {
            SimpleDateFormat inSdf = new SimpleDateFormat("hh:mm a", Locale.ENGLISH);
            Date d = inSdf.parse(time.trim());
            return inSdf.format(d).toUpperCase();
        } catch (Exception e) {
            return time.trim().toUpperCase();
        }
    }

    // GET & POST /api/prescriptions
    static class PrescriptionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=")
                        ? query.split("patientId=")[1].split("&")[0]
                        : "";
                SessionInfo rxGetSession = getSession(exchange);
                if (isPatient(rxGetSession)) patientId = ownPatientId(rxGetSession);
                List<Prescription> list = prescriptionDAO.getPrescriptionsByPatient(patientId);

                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    Prescription p = list.get(i);
                    String pName = p.getPatientName() != null ? p.getPatientName() : "";
                    String pAge = p.getPatientAge() != null ? p.getPatientAge() : "";
                    String pGender = p.getPatientGender() != null ? p.getPatientGender() : "";
                    String pBlood = p.getBloodGroup() != null ? p.getBloodGroup() : "";
                    String docName = p.getDoctorName() != null ? p.getDoctorName() : "";
                    String docDept = p.getDoctorDept() != null ? p.getDoctorDept() : "";
                    String ageGender = !pAge.isEmpty() && !pGender.isEmpty() ? (pAge + " / " + pGender) : (!pAge.isEmpty() ? pAge : pGender);
                    // Normalise legacy double-escaped medicine JSON so browsers can parse it directly.
                    String medsClean = p.getMedicines() != null ? p.getMedicines().replace("\\\"", "\"") : "";

                    sb.append(String.format(
                            "{\"prescriptionId\":\"%s\",\"rxId\":\"%s\",\"appointmentId\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"docName\":\"%s\",\"doctorDept\":\"%s\",\"docDept\":\"%s\",\"patientId\":\"%s\",\"pId\":\"%s\",\"patientName\":\"%s\",\"pName\":\"%s\",\"patient\":\"%s\",\"patientAge\":\"%s\",\"age\":\"%s\",\"pAge\":\"%s\",\"patientGender\":\"%s\",\"gender\":\"%s\",\"pGender\":\"%s\",\"ageGender\":\"%s\",\"bloodGroup\":\"%s\",\"blood\":\"%s\",\"pBlood\":\"%s\",\"diagnosis\":\"%s\",\"medicines\":\"%s\",\"doctorNotes\":\"%s\",\"advice\":\"%s\",\"remarks\":\"%s\",\"followUp\":\"%s\",\"createdDate\":\"%s\",\"date\":\"%s\"}",
                            escape(p.getPrescriptionId()), escape(p.getPrescriptionId()),
                            escape(p.getAppointmentId()),
                            escape(p.getDoctorId()), escape(docName), escape(docName),
                            escape(docDept), escape(docDept),
                            escape(p.getPatientId()), escape(p.getPatientId()),
                            escape(pName), escape(pName), escape(pName),
                            escape(pAge), escape(pAge), escape(pAge),
                            escape(pGender), escape(pGender), escape(pGender),
                            escape(ageGender),
                            escape(pBlood), escape(pBlood), escape(pBlood),
                            escape(p.getDiagnosis()), escape(medsClean),
                            escape(p.getDoctorNotes()), escape(p.getDoctorNotes()), escape(p.getDoctorNotes()),
                            escape(p.getFollowUp()),
                            escape(p.getCreatedDate()), escape(p.getCreatedDate())));
                    if (i < list.size() - 1)
                        sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                SessionInfo rxSession = getSession(exchange);
                String rxRole = rxSession != null ? rxSession.role.toLowerCase() : "";

                String rxId = fields.getOrDefault("prescriptionId", fields.getOrDefault("rxId", "RX-" + (100000 + new Random().nextInt(900000))));
                String apptId = fields.getOrDefault("appointmentId", "").trim();
                String docId = fields.getOrDefault("doctorId", "").trim();
                if (docId.isEmpty() && rxRole.equals("doctor") && rxSession != null) docId = rxSession.userId;
                String pId = fields.getOrDefault("patientId", fields.getOrDefault("pId", "")).trim();
                String pName = fields.getOrDefault("patientName", fields.getOrDefault("pName", fields.getOrDefault("patient", ""))).trim();
                String pAge = fields.getOrDefault("patientAge", fields.getOrDefault("age", fields.getOrDefault("pAge", ""))).trim();
                String pGender = fields.getOrDefault("patientGender", fields.getOrDefault("gender", fields.getOrDefault("pGender", ""))).trim();
                String pBlood = fields.getOrDefault("bloodGroup", fields.getOrDefault("blood", fields.getOrDefault("pBlood", ""))).trim();
                String docName = fields.getOrDefault("doctorName", fields.getOrDefault("docName", "")).trim();
                String docDept = fields.getOrDefault("doctorDept", fields.getOrDefault("docDept", "")).trim();
                String diag = fields.getOrDefault("diagnosis", "").trim();
                String meds = fields.getOrDefault("medicines", fields.getOrDefault("meds", ""));
                String notes = fields.getOrDefault("doctorNotes", fields.getOrDefault("remarks", fields.getOrDefault("advice", "")));
                String followUp = fields.getOrDefault("followUp", "").trim();

                // Complete missing identity fields from the database only
                try (Connection idConn = DBConnection.getConnection()) {
                    if (!apptId.isEmpty()) {
                        try (PreparedStatement psA = idConn.prepareStatement("SELECT * FROM appointments WHERE appointment_id = ? LIMIT 1")) {
                            psA.setString(1, apptId);
                            try (ResultSet rsA = psA.executeQuery()) {
                                if (rsA.next()) {
                                    if (pId.isEmpty()) pId = rsA.getString("patient_id");
                                    if (pName.isEmpty()) pName = rsA.getString("patient_name");
                                    if (docId.isEmpty()) docId = rsA.getString("doctor_id");
                                    if (docName.isEmpty()) docName = rsA.getString("doctor_name");
                                    if (docDept.isEmpty()) docDept = rsA.getString("department");
                                }
                            }
                        }
                    }
                    if (!pId.isEmpty()) {
                        try (PreparedStatement psP = idConn.prepareStatement("SELECT * FROM patients WHERE patient_id = ? OR email = ? LIMIT 1")) {
                            psP.setString(1, pId);
                            psP.setString(2, pId);
                            try (ResultSet rsP = psP.executeQuery()) {
                                if (rsP.next()) {
                                    if (pName.isEmpty()) pName = rsP.getString("name");
                                    if (pAge.isEmpty()) pAge = String.valueOf(rsP.getInt("age"));
                                    if (pGender.isEmpty()) pGender = rsP.getString("gender");
                                    if (pBlood.isEmpty()) pBlood = rsP.getString("blood_group");
                                }
                            }
                        }
                    }
                    if (!docId.isEmpty() && (docName.isEmpty() || docDept.isEmpty())) {
                        try (PreparedStatement psD = idConn.prepareStatement("SELECT * FROM doctors WHERE doctor_id = ? OR LOWER(email) = LOWER(?) LIMIT 1")) {
                            psD.setString(1, docId);
                            psD.setString(2, docId);
                            try (ResultSet rsD = psD.executeQuery()) {
                                if (rsD.next()) {
                                    if (docName.isEmpty()) docName = rsD.getString("name");
                                    if (docDept.isEmpty()) docDept = rsD.getString("department");
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
                if (pId.isEmpty()) {
                    send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Patient is required to save a prescription.\"}");
                    return;
                }

                String todayStr = new java.text.SimpleDateFormat("yyyy-MM-dd").format(new Date());
                Prescription p = new Prescription(rxId, apptId, docId, pId, diag, meds, notes, followUp, todayStr,
                        pName, pAge, pGender, pBlood, docName, docDept);
                boolean ok = prescriptionDAO.createPrescription(p);
                if (ok && apptId != null && !apptId.trim().isEmpty()) {
                    appointmentDAO.updateAppointmentStatus(apptId, "COMPLETED");
                    if (!pName.isEmpty()) {
                        try (Connection conn = DBConnection.getConnection();
                             PreparedStatement ps = conn.prepareStatement("UPDATE appointments SET patient_name = ? WHERE appointment_id = ?")) {
                            ps.setString(1, pName);
                            ps.setString(2, apptId);
                            ps.executeUpdate();
                        } catch (Exception ignored) {}
                    }
                }

                // AUTOMATIC LAB WORKFLOW TRIGGER: every test named in the prescription goes to the lab queue
                String labTestsRaw = fields.getOrDefault("labTests", fields.getOrDefault("lab_tests", "")).trim();
                List<String> labTestNames = new ArrayList<>();
                if (!labTestsRaw.isEmpty()) {
                    String lt = labTestsRaw;
                    if (lt.startsWith("[") && lt.endsWith("]")) lt = lt.substring(1, lt.length() - 1);
                    for (String part : lt.split(",")) {
                        String tName = part.replace("\\", "").replace("\"", "").trim();
                        if (!tName.isEmpty()) labTestNames.add(tName);
                    }
                }
                String labTime = new java.text.SimpleDateFormat("hh:mm a").format(new Date());
                String labCreatedAt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
                List<String> createdLabBookingIds = new ArrayList<>();
                for (String testName : labTestNames) {
                    String labBookingId = "LAB-" + (100000 + new Random().nextInt(900000));
                    LabBooking lb = new LabBooking(labBookingId, pId, pName, pAge, pGender, docId, docName,
                            docDept.isEmpty() ? "General Medicine" : docDept, rxId, testName, todayStr, labTime,
                            "Pending", "Paid", labCreatedAt);
                    if (labBookingDAO.createBooking(lb)) createdLabBookingIds.add(labBookingId);
                }

                // AUTOMATIC PHARMACY WORKFLOW TRIGGER
                String phaToken = "PHA-2026-" + String.format("%05d", (10000 + new Random().nextInt(89999)));
                String orderId = "ORD-" + (100840 + new Random().nextInt(899159));
                String orderDate = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());

                PharmacyOrder pOrder = new PharmacyOrder(orderId, phaToken, pId, docId, rxId, apptId, 0.0, "Unpaid",
                        "Prescription Received", "", "", orderDate);

                List<PharmacyOrderItem> itemList = new ArrayList<>();
                double totalSubtotal = 0;

                if (meds != null && !meds.isEmpty()) {
                    String trimmed = meds.trim();
                    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                        // JSON Array of Medicine Objects
                        try {
                            String inner = trimmed.substring(1, trimmed.length() - 1);
                            String[] jsonObjects = inner.split("(?<=\\}),\\s*(?=\\{)");
                            int idx = 1;
                            for (String objStr : jsonObjects) {
                                Map<String, String> itemMap = parseJsonFlat(objStr);
                                String name = itemMap.getOrDefault("medicineName",
                                        itemMap.getOrDefault("name", "Prescribed Medicine"));
                                String source = itemMap.getOrDefault("source",
                                        itemMap.getOrDefault("medicineSource", "Inventory"));
                                String str = itemMap.getOrDefault("strength", "Standard");
                                int m = tryParseInt(itemMap.getOrDefault("m", itemMap.getOrDefault("morning", "0")), 0);
                                int a = tryParseInt(itemMap.getOrDefault("a", itemMap.getOrDefault("afternoon", "0")), 0);
                                int n = tryParseInt(itemMap.getOrDefault("n", itemMap.getOrDefault("night", "0")), 0);
                                String timing = itemMap.getOrDefault("timing", itemMap.getOrDefault("instructions",
                                        itemMap.getOrDefault("dosage", "")));
                                String duration = itemMap.getOrDefault("duration", itemMap.getOrDefault("days", ""));
                                if (!duration.toLowerCase().contains("day") && !duration.isEmpty()) duration = duration + " Days";
                                int days = tryParseInt(duration.replaceAll("[^0-9]", ""), 5);
                                int qty = tryParseInt(
                                        itemMap.getOrDefault("quantity", itemMap.getOrDefault("qty", "0")), 0);
                                if (qty <= 0)
                                    qty = (m + a + n) * days;
                                if (qty <= 0)
                                    continue;

                                // Ignore manual medicines from Pharmacy Orders
                                if ("Manual".equalsIgnoreCase(source) || "Manual Entry".equalsIgnoreCase(source)
                                        || "External Medicine".equalsIgnoreCase(source)) {
                                    continue;
                                }

                                Medicine medModel = medicineDAO.getMedicineByName(name);
                                double unitPrice = medModel != null ? medModel.getUnitPrice()
                                        : tryParseDouble(itemMap.getOrDefault("unitPrice", "0"), 0);
                                double subtotal = unitPrice * qty;
                                totalSubtotal += subtotal;

                                itemList.add(new PharmacyOrderItem(
                                        "ITM-" + orderId + "-" + idx++,
                                        orderId,
                                        medModel != null ? medModel.getMedicineId() : "",
                                        name,
                                        medModel != null && medModel.getStrength() != null && !medModel.getStrength().isEmpty() ? medModel.getStrength() : str,
                                        timing,
                                        m, a, n,
                                        duration,
                                        qty,
                                        unitPrice,
                                        subtotal,
                                        source != null ? source : "Inventory"));
                            }
                        } catch (Exception e) {
                            System.err.println("JSON Meds Parse Error: " + e.getMessage());
                        }
                    } else {
                        // Semicolon or Newline-delimited Meds
                        String[] medArray = meds.contains(";") ? meds.split(";") : meds.split("\n");
                        int idx = 1;
                        for (String mStr : medArray) {
                            if (mStr.trim().isEmpty())
                                continue;
                            String[] parts = mStr.split(",");
                            String name = parts.length > 0 ? parts[0].trim() : "Prescribed Medicine";
                            int m = parts.length > 1 ? tryParseInt(parts[1].trim(), 1) : 1;
                            int a = parts.length > 2 ? tryParseInt(parts[2].trim(), 0) : 0;
                            int n = parts.length > 3 ? tryParseInt(parts[3].trim(), 1) : 1;
                            String timing = parts.length > 4 ? parts[4].trim() : "After Food";
                            int days = parts.length > 5 ? tryParseInt(parts[5].trim(), 5) : 5;
                            String source = parts.length > 6 ? parts[6].trim() : "Inventory";
                            String strength = parts.length > 7 ? parts[7].trim() : "Standard";

                            int qty = (m + a + n) * days;
                            if (qty <= 0)
                                continue;

                            Medicine medModel = medicineDAO.getMedicineByName(name);
                            double unitPrice = medModel != null ? medModel.getUnitPrice() : 0.0;
                            double subtotal = unitPrice * qty;
                            totalSubtotal += subtotal;

                            itemList.add(new PharmacyOrderItem(
                                    "ITM-" + orderId + "-" + idx++,
                                    orderId,
                                    medModel != null ? medModel.getMedicineId() : "MED" + (100 + idx),
                                    name,
                                    medModel != null && !"Standard".equals(medModel.getStrength())
                                            ? medModel.getStrength()
                                            : strength,
                                    timing,
                                    m, a, n,
                                    days + " Days",
                                    qty,
                                    unitPrice,
                                    subtotal,
                                    source != null ? source : "Inventory"));
                        }
                    }
                }

                if (!itemList.isEmpty()) {
                    double gst = totalSubtotal * 0.05;
                    pOrder.setTotalAmount(totalSubtotal + gst);
                    pharmacyOrderDAO.createOrder(pOrder, itemList);
                } else {
                    phaToken = "";
                    orderId = "";
                }

                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"prescriptionId\":\"%s\",\"rxId\":\"%s\",\"patientName\":\"%s\",\"pharmacyToken\":\"%s\",\"orderId\":\"%s\",\"totalAmount\":%.2f,\"labBookingsCreated\":%d}",
                        ok, escape(rxId), escape(rxId), escape(pName), escape(phaToken), escape(orderId), pOrder.getTotalAmount(), createdLabBookingIds.size()));
            }
        }
    }

    // GET & POST /api/pharmacy/orders
    static class PharmacyOrdersHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo pharmacySession = getSession(exchange);
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=")
                        ? query.split("patientId=")[1].split("&")[0]
                        : "";
                String doctorId = query != null && query.contains("doctorId=")
                        ? query.split("doctorId=")[1].split("&")[0]
                        : "";
                if (isPatient(pharmacySession)) {
                    patientId = ownPatientId(pharmacySession);
                    doctorId = "";
                }

                List<PharmacyOrder> list;
                if (!patientId.isEmpty()) {
                    list = pharmacyOrderDAO.getOrdersByPatient(patientId);
                } else if (!doctorId.isEmpty()) {
                    list = pharmacyOrderDAO.getOrdersByDoctor(doctorId);
                } else {
                    list = pharmacyOrderDAO.getAllOrders();
                }

                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    PharmacyOrder o = list.get(i);
                    String pName = "";
                    if (o.isWalkin() && !o.getCustomerName().isEmpty()) {
                        pName = o.getCustomerName();
                    } else if (o.getPatientId() != null) {
                        try {
                            com.hospital.model.Patient pt = patientDAO.getPatientById(o.getPatientId());
                            if (pt != null && pt.getName() != null) pName = pt.getName();
                        } catch (Exception ignored) {}
                    }
                    if (pName.isEmpty()) pName = "Patient";

                    String dName = "";
                    if (o.getDoctorId() != null) {
                        try {
                            com.hospital.model.Doctor dt = doctorDAO.getDoctorById(o.getDoctorId());
                            if (dt != null && dt.getName() != null) dName = dt.getName();
                        } catch (Exception ignored) {}
                    }
                    if (dName.isEmpty()) dName = o.getDoctorId() != null ? o.getDoctorId() : "Attending Physician";

                    sb.append(String.format(
                            "{\"orderId\":\"%s\",\"pharmacyToken\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"customerName\":\"%s\",\"customerPhone\":\"%s\",\"isWalkin\":%b,\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"prescriptionId\":\"%s\",\"appointmentId\":\"%s\",\"totalAmount\":%.2f,\"paymentStatus\":\"%s\",\"orderStatus\":\"%s\",\"paymentMethod\":\"%s\",\"transactionId\":\"%s\",\"orderDate\":\"%s\"}",
                            escape(o.getOrderId()), escape(o.getPharmacyToken()), escape(o.getPatientId()), escape(pName),
                            escape(o.getCustomerName()), escape(o.getCustomerPhone()), o.isWalkin(), escape(o.getDoctorId()), escape(dName),
                            escape(o.getPrescriptionId()), escape(o.getAppointmentId()), o.getTotalAmount(),
                            escape(o.getPaymentStatus()), escape(o.getOrderStatus()), escape(o.getPaymentMethod()),
                            escape(o.getTransactionId()), escape(o.getOrderDate())));
                    if (i < list.size() - 1)
                        sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> data = parseJsonFlat(body);

                String patientId = data.getOrDefault("patientId", "").trim();
                if (isPatient(pharmacySession)) {
                    patientId = ownPatientId(pharmacySession);
                    if (patientId.isEmpty()) {
                        send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"Patient account has no linked patient ID.\"}");
                        return;
                    }
                }
                if (patientId.isEmpty()) patientId = "PT100842";

                String orderId = "ORD-" + (100000 + (int) (Math.random() * 900000));
                String phaToken = "PHA-2026-" + (10000 + (int) (Math.random() * 90000));
                double totalAmount = tryParseDouble(data.getOrDefault("totalAmount", "0"), 0.0);
                String paymentStatus = data.getOrDefault("paymentStatus", "Paid").trim();
                String paymentMethod = data.getOrDefault("paymentMethod", "UPI").trim();
                String orderStatus = data.getOrDefault("orderStatus", "Pending").trim();
                if (isPatient(pharmacySession)) {
                    // Patients cannot mark their own order as paid or completed.
                    paymentStatus = "Unpaid";
                    orderStatus = "Pending";
                }
                // A zero-value order must never be saved as Paid
                if (totalAmount <= 0) {
                    paymentStatus = "Unpaid";
                    if ("Completed".equalsIgnoreCase(orderStatus) || "Paid".equalsIgnoreCase(orderStatus)) orderStatus = "Price Not Set";
                }
                String docId = data.getOrDefault("doctorId", "Self / Direct Order").trim();
                String rxId = data.getOrDefault("prescriptionId", "DIRECT-BUY").trim();
                String apptId = data.getOrDefault("appointmentId", "DIRECT").trim();
                String txnId = "TXN-" + System.currentTimeMillis();
                String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

                PharmacyOrder pOrder = new PharmacyOrder(
                        orderId, phaToken, patientId, docId, rxId, apptId,
                        totalAmount, paymentStatus, orderStatus, paymentMethod, txnId, nowStr
                );

                List<PharmacyOrderItem> itemList = new ArrayList<>();
                String medName = data.getOrDefault("medicineName", "Prescribed Medicine").trim();
                int qty = tryParseInt(data.getOrDefault("quantity", "1"), 1);
                double unitPrice = tryParseDouble(data.getOrDefault("unitPrice", "0"), 0.0);
                if (unitPrice <= 0 && totalAmount > 0) unitPrice = totalAmount / qty;
                double subtotal = totalAmount > 0 ? totalAmount : (unitPrice * qty);

                itemList.add(new PharmacyOrderItem(
                        "ITEM-" + System.currentTimeMillis(), orderId, "MED-DIRECT", medName,
                        "Standard", "1 Tablet", 1, 0, 1, "5 Days", qty, unitPrice, subtotal, "Inventory"
                ));

                boolean ok = pharmacyOrderDAO.createOrder(pOrder, itemList);

                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"orderId\":\"%s\",\"pharmacyToken\":\"%s\",\"totalAmount\":%.2f}",
                        ok, orderId, phaToken, totalAmount
                ));
            }
        }
    }

    // POST /api/pharmacy/pos-sale - walk-in pharmacy customer (no patient ID needed)
    static class PharmacyPosSaleHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> f = parseJsonFlat(readRequestBodyStr(exchange));
            String customerName = f.getOrDefault("customerName", "").trim();
            String customerPhone = f.getOrDefault("customerPhone", "").trim();
            String paymentMethod = f.getOrDefault("paymentMethod", "Cash").trim();
            String itemsPayload = f.getOrDefault("itemsPayload", "").trim();
            if (customerName.isEmpty() || customerPhone.isEmpty() || itemsPayload.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Customer name, mobile number and at least one medicine are required\"}");
                return;
            }
            String orderId = "ORD-" + (100000 + new Random().nextInt(900000));
            String phaToken = "PHA-2026-" + (10000 + new Random().nextInt(90000));
            String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String txnId = f.getOrDefault("transactionId", "POS" + System.currentTimeMillis());

            List<PharmacyOrderItem> items = new ArrayList<>();
            double total = 0.0;
            int idx = 0;
            for (String row : itemsPayload.split(";")) {
                if (row.trim().isEmpty()) continue;
                String[] parts = row.split("\\|", -1);
                if (parts.length < 4) continue;
                String medId = URLDecoder.decode(parts[0], StandardCharsets.UTF_8.name()).trim();
                String medName = URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name()).trim();
                int qty = tryParseInt(URLDecoder.decode(parts[2], StandardCharsets.UTF_8.name()).trim(), 1);
                double unitPrice = tryParseDouble(URLDecoder.decode(parts[3], StandardCharsets.UTF_8.name()).trim(), 0.0);
                Medicine med = null;
                if (!medId.isEmpty()) {
                    try { med = medicineDAO.getMedicineById(medId); } catch (Exception ignored) {}
                }
                if (med == null && !medName.isEmpty()) {
                    try { med = medicineDAO.getMedicineByName(medName); } catch (Exception ignored) {}
                }
                if (med != null) {
                    if (medName.isEmpty()) medName = med.getMedicineName();
                    if (unitPrice <= 0) unitPrice = med.getUnitPrice();
                }
                if (medName.isEmpty() || qty <= 0 || unitPrice < 0) continue;
                if (unitPrice <= 0) continue;
                double subtotal = unitPrice * qty;
                total += subtotal;
                String strength = med != null && med.getStrength() != null && !med.getStrength().isEmpty() ? med.getStrength() : "Standard";
                items.add(new PharmacyOrderItem("ITEM-" + System.nanoTime() + "-" + (idx++), orderId, medId,
                        medName, strength, "POS Sale", 0, 0, 0, "", qty, unitPrice, subtotal, "Inventory"));
            }
            if (items.isEmpty() || total <= 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Add at least one medicine with a valid price\"}");
                return;
            }
            PharmacyOrder order = new PharmacyOrder(orderId, phaToken, "WALKIN", "Walk-in Customer", "POS", "POS", total, "Paid", "Payment Completed", paymentMethod, txnId, nowStr);
            order.setCustomerName(customerName);
            order.setCustomerPhone(customerPhone);
            order.setWalkin(true);
            boolean ok = pharmacyOrderDAO.createOrder(order, items);
            if (!ok) {
                send(exchange, 500, "application/json", "{\"success\":false,\"message\":\"Could not save walk-in sale\"}");
                return;
            }
            boolean dispensed = pharmacyOrderDAO.markOrderCompleted(orderId);
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"orderId\":\"%s\",\"pharmacyToken\":\"%s\",\"totalAmount\":%.2f,\"transactionId\":\"%s\",\"stockDeducted\":%b,\"message\":\"Walk-in sale saved successfully\"}",
                    escape(orderId), escape(phaToken), total, escape(txnId), dispensed));
        }
    }

    // GET /api/pharmacy/order-items
    static class PharmacyOrderItemsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String orderId = "";
            if (query != null) {
                for (String param : query.split("&")) {
                    String[] pair = param.split("=");
                    if (pair.length > 1 && "orderId".equalsIgnoreCase(pair[0])) {
                        orderId = java.net.URLDecoder.decode(pair[1], "UTF-8");
                        break;
                    }
                }
            }
            SessionInfo itemSession = getSession(exchange);
            if (isPatient(itemSession)) {
                PharmacyOrder ownerOrder = pharmacyOrderDAO.getOrderById(orderId);
                if (ownerOrder == null || ownerOrder.getPatientId() == null || !ownerOrder.getPatientId().trim().equalsIgnoreCase(ownPatientId(itemSession))) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only view your own medicine orders.\"}");
                    return;
                }
            }
            List<PharmacyOrderItem> items = pharmacyOrderDAO.getOrderItems(orderId);


            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < items.size(); i++) {
                PharmacyOrderItem it = items.get(i);
                sb.append(String.format(
                        "{\"itemId\":\"%s\",\"orderId\":\"%s\",\"medicineId\":\"%s\",\"medicineName\":\"%s\",\"strength\":\"%s\",\"dosage\":\"%s\",\"morning\":%d,\"afternoon\":%d,\"night\":%d,\"duration\":\"%s\",\"quantity\":%d,\"unitPrice\":%.2f,\"subtotal\":%.2f}",
                        escape(it.getItemId()), escape(it.getOrderId()), escape(it.getMedicineId()),
                        escape(it.getMedicineName()),
                        escape(it.getStrength()), escape(it.getDosage()), it.getMorning(), it.getAfternoon(),
                        it.getNight(),
                        escape(it.getDuration()), it.getQuantity(), it.getUnitPrice(), it.getSubtotal()));
                if (i < items.size() - 1)
                    sb.append(",");
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // POST /api/pharmacy/generate-bill
    static class PharmacyGenerateBillHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String orderId = fields.getOrDefault("orderId", "");
            double amount = 0;
            try {
                amount = Double.parseDouble(fields.getOrDefault("totalAmount", "0"));
            } catch (Exception ignored) {
            }
            if (amount <= 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Enter a valid bill amount greater than zero.\"}");
                return;
            }

            pharmacyOrderDAO.updateOrderAmount(orderId, amount);
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"orderId\":\"%s\",\"orderStatus\":\"Bill Generated\"}", escape(orderId)));
        }
    }

    // POST /api/pharmacy/set-price
    static class PharmacySetPriceHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String orderId = fields.getOrDefault("orderId", "").trim();
            double amount = tryParseDouble(fields.getOrDefault("totalAmount", "0"), 0.0);
            if (orderId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Order ID is required.\"}");
                return;
            }
            if (amount <= 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Enter a valid price greater than zero.\"}");
                return;
            }
            PharmacyOrder order = pharmacyOrderDAO.getOrderById(orderId);
            if (order == null) {
                send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Order not found.\"}");
                return;
            }
            boolean ok = pharmacyOrderDAO.setOrderPrice(orderId, amount);
            if (!ok) {
                send(exchange, 500, "application/json", "{\"success\":false,\"message\":\"Could not save the price.\"}");
                return;
            }
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"orderId\":\"%s\",\"totalAmount\":%.2f,\"paymentStatus\":\"Unpaid\",\"orderStatus\":\"Price Set\",\"message\":\"Price saved. Collect payment now.\"}",
                    escape(order.getOrderId()), amount));
        }
    }

    // POST /api/pharmacy/pay
    static class PharmacyPayHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String orderId = fields.getOrDefault("orderId", "");
            String payMethod = fields.getOrDefault("paymentMethod", "UPI");
            String txnId = fields.getOrDefault("transactionId", "TXN" + System.currentTimeMillis());

            PharmacyOrder payOrder = pharmacyOrderDAO.getOrderById(orderId);
            if (payOrder == null) {
                send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Order not found.\"}");
                return;
            }
            SessionInfo paySession = getSession(exchange);
            if (isPatient(paySession) && (payOrder.getPatientId() == null || !payOrder.getPatientId().trim().equalsIgnoreCase(ownPatientId(paySession)))) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only pay for your own medicine orders.\"}");
                return;
            }
            if (payOrder.getTotalAmount() <= 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Price not set for this order. Set the medicine price before taking payment.\"}");
                return;
            }

            if ("Pay at Counter".equalsIgnoreCase(payMethod)) {
                pharmacyOrderDAO.updatePayment(orderId, payMethod, "", "Unpaid");
                pharmacyOrderDAO.updateOrderStatus(orderId, "Pending Counter Payment");
                send(exchange, 200, "application/json", String.format(
                        "{\"success\":true,\"orderId\":\"%s\",\"paymentStatus\":\"Unpaid\",\"orderStatus\":\"Pending Counter Payment\"}",
                        escape(orderId)));
                return;
            }

            pharmacyOrderDAO.updatePayment(orderId, payMethod, txnId, "Paid");
            PharmacyOrder order = pharmacyOrderDAO.getOrderById(orderId);
            List<PharmacyOrderItem> items = pharmacyOrderDAO.getOrderItems(orderId);

            if (order != null) {
                String patientName = fields.getOrDefault("patientName", "");
                if (patientName.isEmpty() && order.getPatientId() != null) {
                    try {
                        com.hospital.model.Patient p = patientDAO.getPatientById(order.getPatientId());
                        if (p != null && p.getName() != null) patientName = p.getName();
                    } catch (Exception ignored) {}
                }
                if (patientName.isEmpty()) patientName = "Patient";

                String doctorName = fields.getOrDefault("doctorName", "");
                if (doctorName.isEmpty() && order.getDoctorId() != null) {
                    try {
                        com.hospital.model.Doctor d = doctorDAO.getDoctorById(order.getDoctorId());
                        if (d != null && d.getName() != null) doctorName = d.getName();
                    } catch (Exception ignored) {}
                }
                if (doctorName.isEmpty()) doctorName = "Consulting Doctor";

                com.hospital.service.PDFGenerator.generatePharmacyInvoicePDF(order, items, patientName, doctorName);
            }

            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"orderId\":\"%s\",\"paymentStatus\":\"Paid\",\"orderStatus\":\"Payment Completed\",\"transactionId\":\"%s\"}",
                    escape(orderId), escape(txnId)));
        }
    }

    // POST /api/pharmacy/update-status
    static class PharmacyUpdateStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String orderId = fields.getOrDefault("orderId", "");
            String status = fields.getOrDefault("status", "Dispensed");

            boolean ok = pharmacyOrderDAO.updateOrderStatus(orderId, status);

            if (ok && ("Dispensed".equalsIgnoreCase(status) || status.toLowerCase().contains("dispensed"))) {
                PharmacyOrder order = pharmacyOrderDAO.getOrderById(orderId);
                String pId = (order != null && order.getPatientId() != null) ? order.getPatientId().trim() : "";
                String token = (order != null && order.getPharmacyToken() != null) ? order.getPharmacyToken() : orderId;

                // 1. Automatic Stock Deduction
                List<PharmacyOrderItem> items = pharmacyOrderDAO.getOrderItems(orderId);
                if (items != null) {
                    com.hospital.service.StockManager stockMgr = new com.hospital.service.StockManager();
                    for (PharmacyOrderItem it : items) {
                        if (it.getMedicineId() != null && !it.getMedicineId().isEmpty()) {
                            stockMgr.updateStock(it.getMedicineId(), "Decrease", it.getQuantity(), "Dispensed", "Dispensed order " + orderId);
                        }
                    }
                }

                // 2. Automatically send notification message to Patient Dashboard if valid patientId exists
                if (!pId.isEmpty()) {
                    notificationManager.addPatientNotification(pId, "💊 Pharmacy Order Dispensed",
                            "Your prescribed medication order #" + token + " (" + orderId + ") has been successfully DISPENSED by the pharmacy team and is ready for pickup/delivery.",
                            "PHARMACY_DISPENSED");
                }
            }

            send(exchange, 200, "application/json", String.format(
                    "{\"success\":%b,\"orderId\":\"%s\",\"orderStatus\":\"%s\"}", ok, escape(orderId), escape(status)));
        }
    }

    // GET /api/pharmacy/invoice
    static class PharmacyInvoiceHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String orderId = query != null && query.contains("orderId=") ? query.split("orderId=")[1].split("&")[0]
                    : "";
            PharmacyOrder order = pharmacyOrderDAO.getOrderById(orderId);
            SessionInfo invoiceSession = getSession(exchange);
            if (isPatient(invoiceSession)) {
                if (order == null || order.getPatientId() == null || !order.getPatientId().trim().equalsIgnoreCase(ownPatientId(invoiceSession))) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only view your own medicine invoices.\"}");
                    return;
                }
            }
            List<PharmacyOrderItem> items = pharmacyOrderDAO.getOrderItems(orderId);

            String patientName = "";
            if (query != null && query.contains("patientName=")) {
                try {
                    patientName = URLDecoder.decode(query.split("patientName=")[1].split("&")[0], StandardCharsets.UTF_8.name());
                } catch (Exception ignored) {}
            }
            if (patientName.isEmpty() && order != null && order.getPatientId() != null) {
                try {
                    com.hospital.model.Patient p = patientDAO.getPatientById(order.getPatientId());
                    if (p != null && p.getName() != null) patientName = p.getName();
                } catch (Exception ignored) {}
            }
            if (patientName.isEmpty()) {
                patientName = "Patient";
            }

            String doctorName = "";
            if (query != null && query.contains("doctorName=")) {
                try {
                    doctorName = URLDecoder.decode(query.split("doctorName=")[1].split("&")[0], StandardCharsets.UTF_8.name());
                } catch (Exception ignored) {}
            }
            if (doctorName.isEmpty() && order != null && order.getDoctorId() != null) {
                try {
                    com.hospital.model.Doctor d = doctorDAO.getDoctorById(order.getDoctorId());
                    if (d != null && d.getName() != null) doctorName = d.getName();
                } catch (Exception ignored) {}
            }
            if (doctorName.isEmpty()) doctorName = "Consulting Doctor";

            if (order == null) {
                double totalAmt = 0.0;
                if (query != null && query.contains("totalAmount=")) {
                    try { totalAmt = Double.parseDouble(query.split("totalAmount=")[1].split("&")[0]); } catch (Exception ignored) {}
                }
                String token = orderId.startsWith("PHARM-") || orderId.startsWith("PHA-") ? orderId : ("PHA-" + orderId);
                String now = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());
                order = new PharmacyOrder(orderId, token, "PT1001", doctorName, "RX-DIRECT", "APT-DIRECT", totalAmt, "Paid", "Completed", "UPI", "TXN-" + System.currentTimeMillis(), now);
                items = new ArrayList<>();
            }

            File pdfFile = com.hospital.service.PDFGenerator.generatePharmacyInvoicePDF(order, items, patientName,
                    doctorName);
            String pdfFileName = pdfFile != null ? pdfFile.getName()
                    : "PharmacyInvoice_" + order.getPharmacyToken() + ".pdf";

            send(exchange, 200, "application/json",
                    String.format("{\"success\":true,\"pdfFile\":\"Reports/%s\"}", escape(pdfFileName)));
        }
    }

    private static String buildMedicineListJson(List<Medicine> list) {
        if (list == null || list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            Medicine m = list.get(i);
            double unitPrice = m.getSellingPrice() > 0 ? m.getSellingPrice() : (m.getUnitPrice() > 0 ? m.getUnitPrice() : 45.0);
            sb.append(String.format(
                "{\"medicineId\":\"%s\",\"medicineName\":\"%s\",\"genericName\":\"%s\",\"category\":\"%s\",\"strength\":\"%s\",\"dosageForm\":\"%s\",\"manufacturer\":\"%s\",\"batchNumber\":\"%s\",\"manufacturingDate\":\"%s\",\"expiryDate\":\"%s\",\"purchasePrice\":%.2f,\"sellingPrice\":%.2f,\"unitPrice\":%.2f,\"gstPercentage\":%.2f,\"stockQuantity\":%d,\"minimumStock\":%d,\"rackNumber\":\"%s\",\"supplierName\":\"%s\",\"storageInstructions\":\"%s\",\"prescriptionRequired\":\"%s\",\"status\":\"%s\"}",
                escape(m.getMedicineId()),
                escape(m.getMedicineName() != null ? m.getMedicineName() : "Medicine"),
                escape(m.getGenericName() != null ? m.getGenericName() : m.getMedicineName()),
                escape(m.getCategory() != null ? m.getCategory() : "Tablet"),
                escape(m.getStrength() != null ? m.getStrength() : "Standard"),
                escape(m.getDosageForm() != null ? m.getDosageForm() : "Tablet"),
                escape(m.getManufacturer() != null ? m.getManufacturer() : "Hospital Pharmacy"),
                escape(m.getBatchNumber() != null ? m.getBatchNumber() : "BN-1000"),
                escape(m.getManufacturingDate() != null ? m.getManufacturingDate() : "2024-01-01"),
                escape(m.getExpiryDate() != null ? m.getExpiryDate() : "2028-12-31"),
                m.getPurchasePrice(),
                unitPrice,
                unitPrice,
                m.getGstPercentage(),
                m.getStockQuantity(),
                m.getMinimumStock(),
                escape(m.getRackNumber() != null ? m.getRackNumber() : "R-101"),
                escape(m.getSupplierName() != null ? m.getSupplierName() : "Niramaya Medical"),
                escape(m.getStorageInstructions() != null ? m.getStorageInstructions() : "Cool Dry Place"),
                escape(m.getPrescriptionRequired() != null ? m.getPrescriptionRequired() : "No"),
                escape(m.getStatus() != null ? m.getStatus() : "In Stock")
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    // GET /api/pharmacy/medicines
    static class PharmacyMedicinesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            List<Medicine> list = medicineDAO.getAllMedicines();
            send(exchange, 200, "application/json", buildMedicineListJson(list));
        }
    }

    // GET /api/pharmacy/available-medicines (Non-expired medicines for Doctors)
    static class PharmacyAvailableMedicinesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            List<Medicine> list = medicineDAO.getPrescriptionAvailableMedicines();
            send(exchange, 200, "application/json", buildMedicineListJson(list));
        }
    }

    // POST /api/pharmacy/add-medicine
    static class PharmacyAddMedicineHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> data = parseJsonFlat(body);

            Medicine m = new Medicine();
            String customId = data.getOrDefault("medicineId", data.getOrDefault("code", "")).trim();
            if (customId.isEmpty()) {
                customId = medicineDAO.generateAutoMedicineId();
            }
            m.setMedicineId(customId);
            String name = data.getOrDefault("medicineName", "").trim();
            m.setMedicineName(name);
            m.setGenericName(data.getOrDefault("genericName", name).trim());
            m.setCategory(data.getOrDefault("category", "Tablet").trim());
            m.setStrength(data.getOrDefault("strength", "Standard").trim());
            m.setDosageForm(data.getOrDefault("dosageForm", "Tablet").trim());
            m.setManufacturer(data.getOrDefault("manufacturer", "Hospital Pharmacy").trim());
            String batch = data.getOrDefault("batchNumber", "").trim();
            if (batch.isEmpty()) {
                batch = "BN-" + (1000 + (int) (Math.random() * 9000));
            }
            m.setBatchNumber(batch);
            m.setManufacturingDate(data.getOrDefault("manufacturingDate", "2024-01-01").trim());
            m.setExpiryDate(data.getOrDefault("expiryDate", "2028-12-31").trim());
            m.setPurchasePrice(tryParseDouble(data.getOrDefault("purchasePrice", "0"), 0.0));
            double sellingPrice = tryParseDouble(data.getOrDefault("sellingPrice", "0"), 0.0);
            if (sellingPrice <= 0) sellingPrice = m.getPurchasePrice() > 0 ? m.getPurchasePrice() * 1.25 : 45.0;
            m.setSellingPrice(sellingPrice);
            m.setUnitPrice(sellingPrice);
            m.setGstPercentage(tryParseDouble(data.getOrDefault("gstPercentage", "12"), 12.0));
            m.setStockQuantity(tryParseInt(data.getOrDefault("stockQuantity", "100"), 100));
            m.setMinimumStock(tryParseInt(data.getOrDefault("minimumStock", "15"), 15));
            m.setRackNumber(data.getOrDefault("rackNumber", "R-101").trim());
            m.setStorageInstructions(data.getOrDefault("storageInstructions", "Cool Dry Place").trim());
            m.setPrescriptionRequired(data.getOrDefault("prescriptionRequired", "No").trim());
            m.setSupplierName(data.getOrDefault("supplierName", "Niramaya Supplies").trim());
            m.setSupplierContact(data.getOrDefault("supplierContact", "+91 98765 00000").trim());
            m.setDescription(data.getOrDefault("description", name).trim());

            com.hospital.service.StockManager stockMgr = new com.hospital.service.StockManager();
            String err = stockMgr.validateMedicine(m, false);
            if (err != null && err.contains("Batch Number")) {
                m.setBatchNumber("BN-" + System.currentTimeMillis() % 100000);
                err = stockMgr.validateMedicine(m, false);
            }
            if (err != null) {
                send(exchange, 200, "application/json",
                        String.format("{\"success\":false,\"message\":\"%s\"}", escape(err)));
                return;
            }

            boolean ok = medicineDAO.createMedicine(m);
            if (ok) {
                Medicine saved = medicineDAO.getMedicineById(m.getMedicineId());
                if (saved == null) saved = m;
                notifyInventoryAction(exchange, "Medicine Added", saved);
                notifyLowStockIfNeeded(saved, "Added");
            }
            send(exchange, 200, "application/json",
                    String.format("{\"success\":%b,\"medicineId\":\"%s\"}", ok, escape(m.getMedicineId())));
        }
    }

    // POST /api/pharmacy/edit-medicine
    static class PharmacyEditMedicineHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> data = parseJsonFlat(body);
            String medicineId = data.getOrDefault("medicineId", "").trim();

            Medicine med = medicineDAO.getMedicineById(medicineId);
            if (med == null) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Medicine not found\"}");
                return;
            }

            String name = data.getOrDefault("medicineName", "").trim();
            if (!name.isEmpty()) med.setMedicineName(name);
            String genericName = data.getOrDefault("genericName", "").trim();
            if (!genericName.isEmpty()) med.setGenericName(genericName);
            String category = data.getOrDefault("category", "").trim();
            if (!category.isEmpty()) med.setCategory(category);
            String strength = data.getOrDefault("strength", "").trim();
            if (!strength.isEmpty()) med.setStrength(strength);
            String dosageForm = data.getOrDefault("dosageForm", data.getOrDefault("unit", "")).trim();
            if (!dosageForm.isEmpty()) med.setDosageForm(dosageForm);
            String manufacturer = data.getOrDefault("manufacturer", data.getOrDefault("brand", "")).trim();
            if (!manufacturer.isEmpty()) med.setManufacturer(manufacturer);
            String batchNumber = data.getOrDefault("batchNumber", "").trim();
            if (!batchNumber.isEmpty()) med.setBatchNumber(batchNumber);
            if (data.containsKey("purchasePrice")) {
                med.setPurchasePrice(tryParseDouble(data.get("purchasePrice"), med.getPurchasePrice()));
            }
            if (data.containsKey("sellingPrice")) {
                double sp = tryParseDouble(data.get("sellingPrice"), med.getSellingPrice());
                med.setSellingPrice(sp);
                med.setUnitPrice(sp);
            }
            if (data.containsKey("stockQuantity")) {
                med.setStockQuantity(tryParseInt(data.get("stockQuantity"), med.getStockQuantity()));
            }
            if (data.containsKey("minimumStock") || data.containsKey("lowStockThreshold")) {
                med.setMinimumStock(tryParseInt(data.getOrDefault("minimumStock", data.get("lowStockThreshold")), med.getMinimumStock()));
            }
            if (data.containsKey("expiryDate")) {
                med.setExpiryDate(data.get("expiryDate").trim());
            }
            if (data.containsKey("rackNumber")) {
                med.setRackNumber(data.get("rackNumber").trim());
            }
            if (data.containsKey("supplierName")) {
                med.setSupplierName(data.get("supplierName").trim());
            }
            if (data.containsKey("storageInstructions")) {
                med.setStorageInstructions(data.get("storageInstructions").trim());
            }
            if (data.containsKey("description")) {
                med.setDescription(data.get("description").trim());
            }

            boolean ok = medicineDAO.updateMedicine(med);
            if (ok) {
                Medicine saved = medicineDAO.getMedicineById(med.getMedicineId());
                if (saved == null) saved = med;
                notifyInventoryAction(exchange, "Medicine Details Updated", saved);
                notifyLowStockIfNeeded(saved, "Updated");
            }
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Medicine updated successfully." : "Failed to update medicine in the database."));
        }
    }

    // POST /api/pharmacy/update-stock
    static class PharmacyUpdateStockHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> data = parseJsonFlat(body);

            String medicineId = data.getOrDefault("medicineId", "").trim();
            String actionType = data.getOrDefault("actionType", "Increase").trim();
            int quantity = tryParseInt(data.getOrDefault("quantity", "0"), 0);
            String reason = data.getOrDefault("reason", "Adjustment").trim();
            String remarks = data.getOrDefault("remarks", "").trim();

            if ((data.containsKey("newStock") || data.containsKey("stockQuantity")) && quantity == 0) {
                int target = tryParseInt(data.getOrDefault("newStock", data.get("stockQuantity")), 0);
                Medicine cur = medicineDAO.getMedicineById(medicineId);
                if (cur == null) cur = medicineDAO.getMedicineByName(medicineId);
                if (cur != null) {
                    int diff = target - cur.getStockQuantity();
                    if (diff >= 0) {
                        actionType = "Increase";
                        quantity = diff;
                    } else {
                        actionType = "Decrease";
                        quantity = Math.abs(diff);
                    }
                } else {
                    actionType = "Increase";
                    quantity = target;
                }
            }

            com.hospital.service.StockManager stockMgr = new com.hospital.service.StockManager();
            boolean ok = stockMgr.updateStock(medicineId, actionType, quantity, reason, remarks);
            Medicine updatedMed = medicineDAO.getMedicineById(medicineId);
            if (updatedMed == null) {
                updatedMed = medicineDAO.getMedicineByName(medicineId);
            }
            int remainingStock = updatedMed != null ? updatedMed.getStockQuantity() : 0;
            String status = updatedMed != null ? updatedMed.getStatus() : "";
            if (ok && updatedMed != null) {
                String actor = exchange.getRequestURI().getPath().startsWith("/api/admin/") ? "Admin" : "Pharmacy";
                String title = "Stock Updated: " + updatedMed.getMedicineName() + " (" + updatedMed.getMedicineId() + ")";
                String message = actor + " changed stock of " + updatedMed.getMedicineName() + " (" + updatedMed.getMedicineId() + ") by "
                        + actionType + " " + quantity + ". New stock: " + remainingStock + " units (minimum: " + updatedMed.getMinimumStock()
                        + "). Status: " + status + ". Reason: " + reason + (remarks.isEmpty() ? "" : " - " + remarks) + ". Please review and approve.";
                notificationManager.addNotification(title, message, "INVENTORY_APPROVAL");
                notifyLowStockIfNeeded(updatedMed, "Stock Update");
            }
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"newStock\":%d,\"status\":\"%s\",\"message\":\"%s\"}", ok, remainingStock, escape(status), ok ? "Stock updated" : "Failed to update stock in the database."));
        }
    }

    // DELETE /api/pharmacy/delete-medicine
    static class PharmacyDeleteMedicineHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String medicineId = query != null && query.contains("medicineId=")
                    ? query.split("medicineId=")[1].split("&")[0]
                    : "";

            if (medicineId.isEmpty()) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Medicine ID is required\"}");
                return;
            }

            Medicine existing = medicineDAO.getMedicineById(medicineId);
            boolean ok = medicineDAO.deleteMedicine(medicineId);
            if (ok) {
                String actor = exchange.getRequestURI().getPath().startsWith("/api/admin/") ? "Admin" : "Pharmacy";
                String name = existing != null ? existing.getMedicineName() : medicineId;
                String title = "Medicine Deleted: " + name + " (" + medicineId + ")";
                String message = actor + " deleted medicine " + name + " (" + medicineId + ") from inventory"
                        + (existing != null ? " (stock before delete: " + existing.getStockQuantity() + " units, batch: " + existing.getBatchNumber() + ")" : "")
                        + ". Please review and approve.";
                notificationManager.addNotification(title, message, "INVENTORY_APPROVAL");
            }
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Medicine deleted successfully." : "Medicine not found or could not be deleted."));
        }
    }

    // Shared helper: send an inventory approval message to the Admin dashboard
    private static void notifyInventoryAction(HttpExchange exchange, String action, Medicine med) {
        if (med == null) return;
        String actor = exchange.getRequestURI().getPath().startsWith("/api/admin/") ? "Admin" : "Pharmacy";
        String title = action + ": " + med.getMedicineName() + " (" + med.getMedicineId() + ")";
        String message = actor + " " + action.toLowerCase() + " - " + med.getMedicineName() + " (" + med.getMedicineId() + ")"
                + ", Batch: " + (med.getBatchNumber() != null ? med.getBatchNumber() : "-")
                + ", Stock: " + med.getStockQuantity() + " units (min " + med.getMinimumStock() + ")"
                + ", Selling price: Rs." + String.format("%.2f", med.getSellingPrice())
                + ", Status: " + (med.getStatus() != null ? med.getStatus() : "-") + ". Please review and approve.";
        notificationManager.addNotification(title, message, "INVENTORY_APPROVAL");
    }

    // Shared helper: store a low stock / out of stock alert in the database (no duplicate unread alerts)
    private static void notifyLowStockIfNeeded(Medicine med, String cause) {
        if (med == null) return;
        int stock = med.getStockQuantity();
        int min = med.getMinimumStock() > 0 ? med.getMinimumStock() : 15;
        boolean out = stock <= 0 || "Out of Stock".equalsIgnoreCase(med.getStatus());
        boolean low = stock <= min || "Low Stock".equalsIgnoreCase(med.getStatus());
        if (!out && !low) return;
        String kind = out ? "OUT OF STOCK" : "LOW STOCK";
        String title = (out ? "Out of Stock: " : "Low Stock: ") + med.getMedicineName() + " (" + med.getMedicineId() + ")";
        String message = kind + " alert (" + cause + "): " + med.getMedicineName() + " (" + med.getMedicineId() + ")"
                + " has " + stock + " units left. Minimum stock level is " + min
                + (med.getRackNumber() != null && !med.getRackNumber().isEmpty() ? ". Rack: " + med.getRackNumber() : "")
                + ". Please restock soon.";
        notificationManager.addNotificationOnce(title, message, "LOW_STOCK");
    }

    private static int tryParseInt(String val, int def) {
        try {
            return Integer.parseInt(val.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static double tryParseDouble(String val, double def) {
        try {
            return Double.parseDouble(val.trim());
        } catch (Exception e) {
            return def;
        }
    }

    // GET & POST /api/lab/bookings
    static class LabBookingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=")
                        ? query.split("patientId=")[1].split("&")[0]
                        : "";
                String doctorId = query != null && query.contains("doctorId=")
                        ? query.split("doctorId=")[1].split("&")[0]
                        : "";
                String scope = query != null && query.contains("scope=")
                        ? query.split("scope=")[1].split("&")[0]
                        : "";

                List<com.hospital.model.LabBooking> list;
                SessionInfo bookingSession = getSession(exchange);
                if (bookingSession != null && "patient".equals(normalizeRoleName(bookingSession.role))) {
                    // Patients can only read their own lab bookings. Ignore any patientId sent by the browser.
                    String ownPatientId = bookingSession.userId == null ? "" : bookingSession.userId.trim();
                    list = ownPatientId.isEmpty() ? new ArrayList<>() : labBookingDAO.getBookingsByPatient(ownPatientId);
                } else if (!patientId.isEmpty()) {
                    list = labBookingDAO.getBookingsByPatient(patientId);
                } else if (!doctorId.isEmpty()) {
                    list = labBookingDAO.getBookingsByDoctor(doctorId);
                } else {
                    list = labBookingDAO.getAllBookings();
                }

                send(exchange, 200, "application/json", formatLabBookingsJsonList(list));
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                String bookingId = fields.getOrDefault("bookingId", "LAB-" + (100000 + new Random().nextInt(900000)));
                String pId = fields.getOrDefault("patientId", "");
                SessionInfo bookingCreateSession = getSession(exchange);
                if (bookingCreateSession != null && "patient".equals(normalizeRoleName(bookingCreateSession.role))) {
                    pId = bookingCreateSession.userId == null ? "" : bookingCreateSession.userId.trim();
                }
                String pName = fields.getOrDefault("patientName", "");
                String pAge = fields.getOrDefault("patientAge", "");
                String pGender = fields.getOrDefault("patientGender", "");

                if ((pName.isEmpty() || "Patient".equalsIgnoreCase(pName)) && !pId.isEmpty()) {
                    try {
                        com.hospital.model.Patient pt = patientDAO.getPatientById(pId);
                        if (pt != null && pt.getName() != null && !pt.getName().isEmpty()) {
                            pName = pt.getName();
                            if (pAge.isEmpty() && pt.getAge() > 0) pAge = pt.getAge() + " Yrs";
                            if (pGender.isEmpty() && pt.getGender() != null) pGender = pt.getGender();
                        }
                    } catch (Exception ignored) {}
                }
                if (pName.isEmpty()) pName = "Patient";

                String docId = fields.getOrDefault("doctorId", "");
                String docName = fields.getOrDefault("doctorName", fields.getOrDefault("docName", ""));
                String dept = fields.getOrDefault("department", "");
                if (docName.isEmpty() && !docId.isEmpty()) {
                    try {
                        com.hospital.model.Doctor d = doctorDAO.getDoctorById(docId);
                        if (d != null && d.getName() != null) {
                            docName = d.getName();
                            if (dept.isEmpty() && d.getDepartment() != null) dept = d.getDepartment();
                        }
                    } catch (Exception ignored) {}
                }
                if (docName.isEmpty() || docName.contains("Attending")) {
                    try {
                        List<Appointment> appts = appointmentDAO.getAppointmentsByPatient(pId);
                        if (appts != null && !appts.isEmpty()) {
                            for (Appointment ap : appts) {
                                if (ap.getDoctorName() != null && !ap.getDoctorName().isEmpty() && !ap.getDoctorName().contains("Attending")) {
                                    docName = ap.getDoctorName();
                                    if (dept.isEmpty() && ap.getDepartment() != null) dept = ap.getDepartment();
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (docName.isEmpty() || docName.contains("Attending")) docName = "Consulting Doctor";
                if (dept.isEmpty()) dept = "General Medicine";

                String rxId = fields.getOrDefault("prescriptionId", "RX-1001");
                String testName = fields.getOrDefault("testName", "Routine Lab Panel");
                String date = fields.getOrDefault("bookingDate", "Today");
                String time = fields.getOrDefault("bookingTime", "Morning Slot");
                String status = fields.getOrDefault("status", "Pending");

                com.hospital.model.LabBooking b = new com.hospital.model.LabBooking(bookingId, pId, pName, pAge, pGender, docId, docName, dept, rxId,
                        testName, date, time, status, "Paid", new Date().toString());
                boolean ok = labBookingDAO.createBooking(b);
                send(exchange, 200, "application/json",
                        String.format("{\"success\":%b,\"bookingId\":\"%s\"}", ok, escape(bookingId)));
            }
        }
    }

    // POST /api/lab/payments
    static class LabPaymentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                String payId = fields.getOrDefault("paymentId", "PAY-" + (100000 + new Random().nextInt(900000)));
                String bookId = fields.getOrDefault("bookingId", "LAB-1001");
                String pId = fields.getOrDefault("patientId", "PT100842");
                SessionInfo paymentCreateSession = getSession(exchange);
                if (isPatient(paymentCreateSession)) {
                    LabBooking paymentBooking = labBookingDAO.getBookingById(bookId);
                    if (paymentBooking == null) {
                        send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Lab booking not found.\"}");
                        return;
                    }
                    if (paymentBooking.getPatientId() == null || !paymentBooking.getPatientId().trim().equalsIgnoreCase(ownPatientId(paymentCreateSession))) {
                        send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only pay for your own lab bookings.\"}");
                        return;
                    }
                    pId = ownPatientId(paymentCreateSession);
                }
                double amount = Double.parseDouble(fields.getOrDefault("amount", "1500"));
                String method = fields.getOrDefault("paymentMethod", "UPI");
                String txnId = fields.getOrDefault("transactionId", "TXN" + System.currentTimeMillis());

                com.hospital.model.LabPayment pay = new com.hospital.model.LabPayment(payId, bookId, pId, amount,
                        method, txnId, "Success", new Date().toString());
                boolean ok = labPaymentDAO.createPayment(pay);
                send(exchange, 200, "application/json",
                        String.format("{\"success\":%b,\"paymentId\":\"%s\",\"transactionId\":\"%s\"}", ok,
                                escape(payId), escape(txnId)));
            } else if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=") ? query.split("patientId=")[1].split("&")[0] : "";
                SessionInfo paymentSession = getSession(exchange);
                List<com.hospital.model.LabPayment> list;
                if (paymentSession != null && "patient".equals(normalizeRoleName(paymentSession.role))) {
                    String ownPatientId = paymentSession.userId == null ? "" : paymentSession.userId.trim();
                    list = ownPatientId.isEmpty() ? new ArrayList<>() : labPaymentDAO.getPaymentsByPatient(ownPatientId);
                } else {
                    list = patientId.isEmpty() ? labPaymentDAO.getPaymentsByPatient("PT100842") : labPaymentDAO.getPaymentsByPatient(patientId);
                }
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    com.hospital.model.LabPayment p = list.get(i);
                    sb.append(String.format("{\"paymentId\":\"%s\",\"bookingId\":\"%s\",\"patientId\":\"%s\",\"amount\":%.2f,\"paymentMethod\":\"%s\",\"transactionId\":\"%s\",\"paymentStatus\":\"%s\",\"paymentDate\":\"%s\"}",
                            escape(p.getPaymentId()), escape(p.getBookingId()), escape(p.getPatientId()), p.getAmount(), escape(p.getPaymentMethod()), escape(p.getTransactionId()), escape(p.getPaymentStatus()), escape(p.getPaymentDate())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else {
                send(exchange, 405, "application/json", "{\"error\":\"Method Not Allowed\"}");
            }
        }
    }

    // POST /api/lab/pay
    static class LabPayHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String bookingId = fields.getOrDefault("bookingId", "");
            String patientId = fields.getOrDefault("patientId", "");
            String paymentMethod = fields.getOrDefault("paymentMethod", "UPI");
            double amount = 0;
            try {
                amount = Double.parseDouble(fields.getOrDefault("amount", "0"));
            } catch (Exception ignored) {}
            SessionInfo labPaySession = getSession(exchange);
            if (isPatient(labPaySession)) {
                LabBooking payBooking = labBookingDAO.getBookingById(bookingId);
                if (payBooking == null) {
                    send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Lab booking not found.\"}");
                    return;
                }
                if (payBooking.getPatientId() == null || !payBooking.getPatientId().trim().equalsIgnoreCase(ownPatientId(labPaySession))) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only pay for your own lab bookings.\"}");
                    return;
                }
                patientId = ownPatientId(labPaySession);
            }

            if ("Pay at Counter".equalsIgnoreCase(paymentMethod)) {
                labBookingDAO.updatePaymentStatusAndMethod(bookingId, "Unpaid", "Pay at Counter");
                send(exchange, 200, "application/json", String.format(
                        "{\"success\":true,\"bookingId\":\"%s\",\"paymentStatus\":\"Unpaid\",\"paymentMethod\":\"Pay at Counter\"}",
                        escape(bookingId)));
                return;
            }

            String payId = "PAY-" + (100000 + new Random().nextInt(900000));
            String txnId = fields.getOrDefault("transactionId", "TXN" + System.currentTimeMillis());
            labBookingDAO.updatePaymentStatusAndMethod(bookingId, "Paid", paymentMethod);
            com.hospital.model.LabPayment pay = new com.hospital.model.LabPayment(payId, bookingId, patientId, amount,
                    paymentMethod, txnId, "Success", new Date().toString());
            labPaymentDAO.createPayment(pay);

            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"bookingId\":\"%s\",\"paymentId\":\"%s\",\"transactionId\":\"%s\",\"paymentStatus\":\"Paid\"}",
                    escape(bookingId), escape(payId), escape(txnId)));
        }
    }

    // POST /api/lab/pos-booking - walk-in lab customer (no patient ID needed)
    static class LabPosBookingHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> f = parseJsonFlat(readRequestBodyStr(exchange));
            String customerName = f.getOrDefault("customerName", "").trim();
            String customerPhone = f.getOrDefault("customerPhone", "").trim();
            String testName = f.getOrDefault("testName", "").trim();
            if (customerName.isEmpty() || customerPhone.isEmpty() || testName.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Customer name, mobile number and test name are required\"}");
                return;
            }
            double amount = tryParseDouble(f.getOrDefault("amount", "0"), 0.0);
            if (amount < 0) amount = 0;
            String paymentMethod = f.getOrDefault("paymentMethod", "Cash").trim();
            String age = f.getOrDefault("patientAge", "").trim();
            String gender = f.getOrDefault("patientGender", "").trim();
            String bookingId = "LAB-" + (100000 + new Random().nextInt(900000));
            String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
            String time = new SimpleDateFormat("hh:mm a").format(new Date());
            String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
            String payStatus = amount > 0 ? "Paid" : "Unpaid";
            String txnId = f.getOrDefault("transactionId", "POS" + System.currentTimeMillis());

            LabBooking booking = new LabBooking(bookingId, "WALKIN", customerName, age, gender, "", "Walk-in / Self", "Diagnostics", "POS", testName, date, time, "Pending", payStatus, now);
            booking.setPatientPhone(customerPhone);
            booking.setWalkin(true);
            booking.setAmount(amount);
            booking.setPaymentMethod(paymentMethod);
            boolean ok = labBookingDAO.createBooking(booking);
            if (!ok) {
                send(exchange, 500, "application/json", "{\"success\":false,\"message\":\"Could not save walk-in lab booking\"}");
                return;
            }
            String payId = "";
            if (amount > 0) {
                payId = "PAY-" + (100000 + new Random().nextInt(900000));
                labPaymentDAO.createPayment(new LabPayment(payId, bookingId, "WALKIN", amount, paymentMethod, txnId, "Success", now));
            }
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"bookingId\":\"%s\",\"paymentId\":\"%s\",\"transactionId\":\"%s\",\"amount\":%.2f,\"paymentStatus\":\"%s\",\"message\":\"Walk-in lab booking saved successfully\"}",
                    escape(bookingId), escape(payId), escape(txnId), amount, escape(payStatus)));
        }
    }

    // GET & POST /api/lab/reports
    static class LabReportsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=")
                        ? query.split("patientId=")[1].split("&")[0]
                        : "";
                String doctorId = query != null && query.contains("doctorId=")
                        ? query.split("doctorId=")[1].split("&")[0]
                        : "";
                String scope = query != null && query.contains("scope=")
                        ? query.split("scope=")[1].split("&")[0]
                        : "";
                String searchQuery = query != null && query.contains("search=")
                        ? query.split("search=")[1].split("&")[0]
                        : "";

                SessionInfo reportSession = getSession(exchange);
                if (reportSession != null && "patient".equals(normalizeRoleName(reportSession.role))) {
                    // Patients can only read their own lab reports. Ignore search, doctor and scope filters.
                    patientId = reportSession.userId == null ? "" : reportSession.userId.trim();
                    doctorId = "";
                    scope = "";
                    searchQuery = "";
                }

                List<com.hospital.model.LabReport> list;
                if (!searchQuery.isEmpty()) {
                    list = labReportDAO.searchReports(searchQuery);
                } else if (!patientId.isEmpty()) {
                    list = labReportDAO.getReportsByPatient(patientId);
                } else if (!doctorId.isEmpty()) {
                    list = labReportDAO.getReportsByDoctor(doctorId);
                } else if ("all".equalsIgnoreCase(scope)) {
                    list = labReportDAO.getAllReports();
                } else {
                    list = new ArrayList<>();
                }

                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    com.hospital.model.LabReport r = list.get(i);
                    String pName = r.getPatientName() != null ? r.getPatientName().trim() : "";
                    String pAge = r.getPatientAge() != null ? r.getPatientAge().trim() : "";
                    String pGender = r.getPatientGender() != null ? r.getPatientGender().trim() : "";
                    if (pName.isEmpty() || "Patient".equalsIgnoreCase(pName)) {
                        if (r.getPatientId() != null && !r.getPatientId().isEmpty()) {
                            try {
                                com.hospital.model.Patient pt = patientDAO.getPatientById(r.getPatientId());
                                if (pt != null) {
                                    if (pt.getName() != null && !pt.getName().isEmpty()) pName = pt.getName();
                                    if (pAge.isEmpty() && pt.getAge() > 0) pAge = pt.getAge() + " Yrs";
                                    if (pGender.isEmpty() && pt.getGender() != null) pGender = pt.getGender();
                                }
                            } catch(Exception ignored){}
                        }
                        if ((pName.isEmpty() || "Patient".equalsIgnoreCase(pName)) && r.getBookingId() != null && !r.getBookingId().isEmpty()) {
                            try {
                                com.hospital.model.LabBooking bk = labBookingDAO.getBookingById(r.getBookingId());
                                if (bk != null && bk.getPatientName() != null && !bk.getPatientName().isEmpty()) {
                                    pName = bk.getPatientName();
                                    if (pAge.isEmpty() && bk.getPatientAge() != null) pAge = bk.getPatientAge();
                                    if (pGender.isEmpty() && bk.getPatientGender() != null) pGender = bk.getPatientGender();
                                }
                            } catch(Exception ignored){}
                        }
                    }
                    if (pName.isEmpty()) pName = "Patient";
                    if (pAge.isEmpty()) pAge = "28 Yrs";
                    if (pGender.isEmpty()) pGender = "Male";

                    String dName = r.getDoctorName() != null ? r.getDoctorName().trim() : "";
                    String dept = r.getDepartment() != null ? r.getDepartment().trim() : "";
                    if (dName.isEmpty() || dName.contains("Attending") || dName.equalsIgnoreCase("null")) {
                        if (r.getDoctorId() != null && !r.getDoctorId().isEmpty()) {
                            try {
                                com.hospital.model.Doctor dt = doctorDAO.getDoctorById(r.getDoctorId());
                                if (dt != null && dt.getName() != null) dName = dt.getName();
                                if (dept.isEmpty() && dt != null && dt.getDepartment() != null) dept = dt.getDepartment();
                            } catch(Exception ignored){}
                        }
                        if (dName.isEmpty() || dName.contains("Attending")) {
                            try {
                                List<Appointment> appts = appointmentDAO.getAppointmentsByPatient(r.getPatientId());
                                if (appts != null && !appts.isEmpty()) {
                                    for (Appointment ap : appts) {
                                        if (ap.getDoctorName() != null && !ap.getDoctorName().isEmpty() && !ap.getDoctorName().contains("Attending")) {
                                            dName = ap.getDoctorName();
                                            if (dept.isEmpty() && ap.getDepartment() != null) dept = ap.getDepartment();
                                            break;
                                        }
                                    }
                                }
                            } catch(Exception ignored){}
                        }
                    }
                    if (dName.isEmpty() || dName.contains("Attending")) dName = "Consulting Doctor";
                    if (dept.isEmpty()) dept = "General Medicine";

                    sb.append(String.format(
                            "{\"reportId\":\"%s\",\"bookingId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"patientAge\":\"%s\",\"patientGender\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"%s\",\"testName\":\"%s\",\"result\":\"%s\",\"observation\":\"%s\",\"remarks\":\"%s\",\"reportFile\":\"%s\",\"uploadedBy\":\"%s\",\"verifiedBy\":\"%s\",\"reportDate\":\"%s\",\"status\":\"%s\",\"testDataJson\":\"%s\"}",
                            escape(r.getReportId()), escape(r.getBookingId()), escape(r.getPatientId()),
                            escape(pName),
                            escape(pAge), escape(pGender), escape(r.getDoctorId()),
                            escape(dName),
                            escape(dept), escape(r.getTestName()), escape(r.getResult()),
                            escape(r.getObservation()),
                            escape(r.getRemarks()), escape(r.getReportFile()), escape(r.getUploadedBy()),
                            escape(r.getVerifiedBy()),
                            escape(r.getReportDate()), escape(r.getStatus()),
                            escape((r.getTestDataJson() == null ? "" : r.getTestDataJson()).replace("\\\"", "\"")).replace("\n", " ").replace("\r", " ")));
                    if (i < list.size() - 1)
                        sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                String repId = fields.getOrDefault("reportId", "REP-" + (100000 + new Random().nextInt(900000)));
                String bookId = fields.getOrDefault("bookingId", "LAB-1001");
                String pId = fields.getOrDefault("patientId", "");
                String pName = fields.getOrDefault("patientName", "Patient");
                String pAge = fields.getOrDefault("patientAge", "");
                String pGender = fields.getOrDefault("patientGender", "");

                // Ensure the real patient name is resolved from DB or lab booking
                if ((pName.isEmpty() || "Patient".equalsIgnoreCase(pName) || pName.toLowerCase().startsWith("rekha")) && !pId.isEmpty()) {
                    try {
                        com.hospital.model.Patient pat = patientDAO.getPatientById(pId);
                        if (pat != null && pat.getName() != null && !pat.getName().isEmpty()) {
                            pName = pat.getName();
                            if (pAge.isEmpty() && pat.getAge() > 0) pAge = String.valueOf(pat.getAge());
                            if (pGender.isEmpty() && pat.getGender() != null) pGender = pat.getGender();
                        }
                    } catch (Exception ignored) {}
                }
                if ((pName.isEmpty() || "Patient".equalsIgnoreCase(pName) || pName.toLowerCase().startsWith("rekha")) && !bookId.isEmpty()) {
                    try {
                        com.hospital.model.LabBooking bk = labBookingDAO.getBookingById(bookId);
                        if (bk != null && bk.getPatientName() != null && !bk.getPatientName().isEmpty()) {
                            pName = bk.getPatientName();
                            if (pAge.isEmpty() && bk.getPatientAge() != null) pAge = bk.getPatientAge();
                            if (pGender.isEmpty() && bk.getPatientGender() != null) pGender = bk.getPatientGender();
                        }
                    } catch (Exception ignored) {}
                }

                String docId = fields.getOrDefault("doctorId", "");
                String docName = fields.getOrDefault("doctorName", fields.getOrDefault("docName", ""));
                String dept = fields.getOrDefault("department", "");
                if (docName.isEmpty() && !docId.isEmpty()) {
                    try {
                        com.hospital.model.Doctor d = doctorDAO.getDoctorById(docId);
                        if (d != null && d.getName() != null) {
                            docName = d.getName();
                            if (dept.isEmpty() && d.getDepartment() != null) dept = d.getDepartment();
                        }
                    } catch (Exception ignored) {}
                }
                if (docName.isEmpty() || docName.contains("Attending")) {
                    try {
                        List<Appointment> appts = appointmentDAO.getAppointmentsByPatient(pId);
                        if (appts != null && !appts.isEmpty()) {
                            for (Appointment ap : appts) {
                                if (ap.getDoctorName() != null && !ap.getDoctorName().isEmpty() && !ap.getDoctorName().contains("Attending")) {
                                    docName = ap.getDoctorName();
                                    if (dept.isEmpty() || dept.equals("General Medicine")) dept = ap.getDepartment();
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (docName.isEmpty() || docName.contains("Attending")) docName = "Consulting Doctor";
                if (dept.isEmpty()) dept = "General Medicine";
                String testName = fields.getOrDefault("testName", "Complete Blood Count (CBC)");
                String result = fields.getOrDefault("result", "Normal Clinical Limits");
                String obs = fields.getOrDefault("observation",
                        "Observed parameters lie within normal diagnostic reference intervals.");
                String remarks = fields.getOrDefault("remarks", "No pathology detected.");
                String testDataJson = fields.getOrDefault("testDataJson", "");
                String repDate = fields.getOrDefault("reportDate",
                        new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date()));
                String pdfFileName = "LabReport_" + pId + "_" + repId + ".pdf";

                com.hospital.model.LabReport rep = new com.hospital.model.LabReport(
                        repId, bookId, pId, pName, pAge, pGender, docId, docName, dept, testName,
                        result, obs, remarks, testDataJson, pdfFileName, "Senior Lab Tech",
                        docName + " (Verified)", repDate, "Ready");

                boolean ok = labReportDAO.createReport(rep);
                labBookingDAO.updateStatus(bookId, "Completed");

                // Generate PDF File
                File pdfFile = com.hospital.service.PDFGenerator.generateReportPDF(rep, null);

                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"reportId\":\"%s\",\"pdfFile\":\"%s\"}",
                        ok, escape(repId), escape(pdfFileName)));
            }
        }
    }

    // GET /api/documents/lab-report?reportId=... | /api/documents/pharmacy-invoice?orderId=... | /api/documents/prescription?prescriptionId=...
    static class DocumentHandler implements HttpHandler {
        final String kind;
        DocumentHandler(String kind) { this.kind = kind; }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            SessionInfo s = getSession(exchange);
            if (s == null) {
                send(exchange, 401, "application/json", "{\"success\":false,\"authRequired\":true,\"message\":\"Please sign in to view documents.\"}");
                return;
            }
            String role = normalizeRoleName(s.role);
            String userId = s.userId != null ? s.userId.trim() : "";
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String id = q.getOrDefault("id", "").trim();
            if (id.isEmpty()) {
                if ("lab".equals(kind)) id = q.getOrDefault("reportId", "").trim();
                else if ("invoice".equals(kind)) id = q.getOrDefault("orderId", q.getOrDefault("invoiceId", "")).trim();
                else id = q.getOrDefault("prescriptionId", q.getOrDefault("rxId", "")).trim();
            }
            boolean download = queryIsDownload(exchange);
            byte[] bytes; String filename; String ownerPatientId = "";

            if ("lab".equals(kind)) {
                if (id.isEmpty()) { send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"reportId is required\"}"); return; }
                com.hospital.model.LabReport rep = labReportDAO.getReportById(id);
                if (rep == null) { send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Report not found\"}"); return; }
                ownerPatientId = rep.getPatientId() == null ? "" : rep.getPatientId().trim();
                bytes = com.hospital.service.HospitalDocuments.labReportPdf(rep);
                filename = "Niramaya_Lab_Report_" + id + ".pdf";
                if (download) { try { labReportDAO.logDownload(id); } catch (Exception ignored) {} }
            } else if ("invoice".equals(kind)) {
                if (id.isEmpty()) { send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"orderId is required\"}"); return; }
                com.hospital.model.PharmacyOrder ord = pharmacyOrderDAO.getOrderById(id);
                if (ord == null) { send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Invoice not found\"}"); return; }
                ownerPatientId = ord.getPatientId() == null ? "" : ord.getPatientId().trim();
                bytes = com.hospital.service.HospitalDocuments.pharmacyInvoicePdf(ord.getOrderId());
                filename = "Niramaya_Pharmacy_Invoice_" + ord.getOrderId() + ".pdf";
                if (download) { try { pharmacyOrderDAO.logInvoiceDownload(ord.getOrderId()); } catch (Exception ignored) {} }
            } else {
                if (id.isEmpty()) { send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"prescriptionId is required\"}"); return; }
                com.hospital.model.Prescription rx = prescriptionDAO.getPrescriptionById(id);
                if (rx == null) { send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Prescription not found\"}"); return; }
                ownerPatientId = rx.getPatientId() == null ? "" : rx.getPatientId().trim();
                bytes = com.hospital.service.HospitalDocuments.prescriptionPdf(rx);
                filename = "Niramaya_Prescription_" + id + ".pdf";
                if (download) { try { prescriptionDAO.logDownload(id); } catch (Exception ignored) {} }
            }

            if ("patient".equals(role) && !ownerPatientId.equalsIgnoreCase(userId)) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only access your own documents.\"}");
                return;
            }
            if (bytes == null || bytes.length == 0) {
                send(exchange, 500, "application/json", "{\"success\":false,\"message\":\"Could not generate document\"}");
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/pdf");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Content-Disposition", (download ? "attachment" : "inline") + "; filename=\"" + filename + "\"");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
    }

    private static String extractLastToken(String filename) {
        if (filename == null) return "";
        String base = filename.replaceAll("(?i)\\.(pdf|html|htm)$", "");
        String last = base;
        if (base.contains("_")) {
            String[] parts = base.split("_");
            last = parts[parts.length - 1];
        } else if (base.contains("/")) {
            last = base.substring(base.lastIndexOf('/') + 1);
        }
        return last.trim();
    }

    private static boolean queryIsDownload(HttpExchange exchange) {
        String query = exchange.getRequestURI().getQuery();
        return query != null && (query.contains("download=true") || query.contains("download=1"));
    }

    static class OtpHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String email = "";
            try {
                String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(raw);
                email = fields.getOrDefault("email", "").trim().toLowerCase(Locale.ROOT);
            } catch (Exception ignored) {}
            RateLimiter.Decision otpLimit = RateLimiter.check("otp", "email:" + email + "|ip:" + clientIp(exchange));
            if (!otpLimit.allowed) {
                sendRateLimit(exchange, otpLimit, "otp");
                return;
            }
            // Never return an OTP value in the HTTP response.
            String otp = generateSixDigitOtp();
            System.out.println("[OTP REQUEST] A verification code was generated. Deliver it through a verified channel. Code: " + otp);
            send(exchange, 200, "application/json",
                    "{\"success\":true,\"message\":\"If the contact is valid, a verification code has been sent.\"}");
        }
    }

    // One-time password recovery codes (valid for 10 minutes, single use)
    private static final class ResetOtpEntry {
        final String otpHash;
        final long expiresAt;
        int failedAttempts;
        ResetOtpEntry(String otpHash, long expiresAt) { this.otpHash = otpHash; this.expiresAt = expiresAt; }
    }
    private static final Map<String, ResetOtpEntry> PASSWORD_RESET_OTPS = new ConcurrentHashMap<>();
    private static final long RESET_OTP_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_RESET_OTP_ATTEMPTS = 5;

    static class ForgotPasswordHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String email = fields.getOrDefault("email", "").trim().toLowerCase();
            if (email.isEmpty() || !email.contains("@")) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Please enter a valid registered email address.\"}");
                return;
            }
            RateLimiter.Decision otpLimit = RateLimiter.check("otp", "email:" + email + "|ip:" + clientIp(exchange));
            if (!otpLimit.allowed) {
                sendRateLimit(exchange, otpLimit, "otp");
                return;
            }
            String otp = generateSixDigitOtp();
            PASSWORD_RESET_OTPS.put(email, new ResetOtpEntry(PasswordUtil.hash(otp), System.currentTimeMillis() + RESET_OTP_TTL_MS));
            // This project has no configured email/SMS provider. Log the code on the server only; never return it in the API.
            System.out.println("[PASSWORD RESET] Recovery code for " + email + ": " + otp + " (valid 10 minutes). Deliver through a verified channel.");
            send(exchange, 200, "application/json",
                    "{\"success\":true,\"message\":\"If this email is registered, a recovery code has been sent. Check your email or contact hospital support.\"}");
        }
    }

    static class ResetPasswordHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String email = fields.getOrDefault("email", "").trim().toLowerCase();
            String otp = fields.getOrDefault("otp", "").trim();
            String password = fields.getOrDefault("password", "");
            String confirmPassword = fields.getOrDefault("confirmPassword", fields.getOrDefault("confirm_password", "")).trim();

            if (email.isEmpty() || otp.isEmpty()) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Email and OTP code are required.\"}");
                return;
            }
            RateLimiter.Decision resetLimit = RateLimiter.check("otp", "email:" + email + "|ip:" + clientIp(exchange));
            if (!resetLimit.allowed) {
                sendRateLimit(exchange, resetLimit, "otp");
                return;
            }
            if (password.length() < 6) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Password must be at least 6 characters long.\"}");
                return;
            }
            if (!confirmPassword.isEmpty() && !confirmPassword.equals(password)) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Passwords do not match. Please check and re-enter.\"}");
                return;
            }
            ResetOtpEntry entry = PASSWORD_RESET_OTPS.get(email);
            if (entry == null || entry.expiresAt < System.currentTimeMillis()) {
                PASSWORD_RESET_OTPS.remove(email);
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Invalid or expired OTP code. Please request a new code.\"}");
                return;
            }
            if (!PasswordUtil.verify(otp, entry.otpHash)) {
                entry.failedAttempts++;
                if (entry.failedAttempts >= MAX_RESET_OTP_ATTEMPTS) PASSWORD_RESET_OTPS.remove(email);
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"Invalid or expired OTP code. Please request a new code.\"}");
                return;
            }

            String newHash = PasswordUtil.hash(password);
            int updated = 0;
            String[] tables = {"users", "doctors", "nurses", "pharmacy_staff", "lab_technicians", "staff"};
            try (Connection conn = DBConnection.getConnection()) {
                for (String table : tables) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE " + table + " SET password = ? WHERE LOWER(email) = LOWER(?)")) {
                        ps.setString(1, newHash);
                        ps.setString(2, email);
                        updated += ps.executeUpdate();
                    } catch (SQLException ignored) {}
                }
            } catch (SQLException e) {
                System.err.println("Password reset DB error: " + e.getMessage());
            }
            if (updated == 0) {
                send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"No account was found for this email address.\"}");
                return;
            }
            PASSWORD_RESET_OTPS.remove(email);
            invalidateSessionsForEmail(email);
            send(exchange, 200, "application/json", "{\"success\":true,\"message\":\"Password reset successfully. You can now log in with your new password.\"}");
        }
    }

    static class StatsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            send(exchange, 200, "application/json",
                    "{\"labels\":[\"Mon\",\"Tue\",\"Wed\",\"Thu\",\"Fri\",\"Sat\",\"Sun\"],\"revenue\":[42000,51000,47500,61000,58500,39000,33500],\"appointments\":[38,44,41,52,49,30,26]}");
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type",
                    contentType + (contentType.contains("charset") ? "" : "; charset=utf-8"));
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
            System.out.println("[HTTP RES] " + exchange.getRequestMethod() + " " + exchange.getRequestURI() + " | Status: " + status);
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("headers already sent")) {
                return;
            }
            throw e;
        }
    }

    private static Map<String, String> parseJsonFlat(String json) {
        Map<String, String> map = new HashMap<>();
        json = json.trim();
        boolean jsonBody = json.startsWith("{");
        if (jsonBody)
            json = json.substring(1);
        if (json.endsWith("}"))
            json = json.substring(0, json.length() - 1);
        for (String pair : json.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)")) {
            String[] kv = pair.split(":", 2);
            if (kv.length == 2) {
                String key = stripQuotes(kv[0].trim());
                String val = stripQuotes(kv[1].trim());
                if (!jsonBody) {
                    try {
                        val = URLDecoder.decode(val, StandardCharsets.UTF_8.name());
                    } catch (Exception ignored) {
                    }
                }
                map.put(key, val);
            }
        }
        return map;
    }

    private static String stripQuotes(String s) {
        if (s == null)
            return "";
        s = s.trim();
        while ((s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) ||
               (s.startsWith("\\\"") && s.endsWith("\\\"") && s.length() >= 4)) {
            if (s.startsWith("\\\"") && s.endsWith("\\\"")) {
                s = s.substring(2, s.length() - 2).trim();
            } else if (s.startsWith("\"") && s.endsWith("\"")) {
                s = s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    private static String escape(String s) {
        if (s == null)
            return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // =========================================================
    // ADMIN MODULE API HANDLERS
    // =========================================================
    static class AdminStatsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                Map<String, Object> stats = adminDAO.getDashboardStats();
                StringBuilder json = new StringBuilder("{");
                int idx = 0;
                for (Map.Entry<String, Object> entry : stats.entrySet()) {
                    json.append("\"").append(escape(entry.getKey())).append("\":").append(entry.getValue());
                    if (++idx < stats.size()) json.append(",");
                }
                json.append("}");
                send(exchange, 200, "application/json", json.toString());
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    static class AdminGlobalSearchHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String query = q.getOrDefault("q", q.getOrDefault("query", "")).trim();
            if (query.isEmpty()) {
                send(exchange, 200, "application/json", "{\"success\":true,\"patients\":[],\"staff\":[],\"appointments\":[]}");
                return;
            }

            List<Patient> patients = patientDAO.searchPatients(query);
            List<Map<String, String>> staff = adminDAO.searchStaff(query);

            StringBuilder sb = new StringBuilder("{\"success\":true,");
            sb.append("\"patients\":[");
            for (int i = 0; i < patients.size(); i++) {
                Patient p = patients.get(i);
                sb.append(String.format("{\"id\":\"%s\",\"name\":\"%s\",\"phone\":\"%s\",\"email\":\"%s\"}",
                    escape(p.getPatientId()), escape(p.getName()), escape(p.getPhone()), escape(p.getEmail())));
                if (i < patients.size() - 1) sb.append(",");
            }
            sb.append("],\"staff\":[");
            for (int i = 0; i < staff.size(); i++) {
                Map<String, String> s = staff.get(i);
                sb.append(String.format("{\"code\":\"%s\",\"name\":\"%s\",\"role\":\"%s\",\"dept\":\"%s\"}",
                    escape(s.get("employeeCode")), escape(s.get("name")), escape(s.get("role")), escape(s.get("department"))));
                if (i < staff.size() - 1) sb.append(",");
            }
            sb.append("]}");

            send(exchange, 200, "application/json", sb.toString());
        }
    }

    static class AdminStaffHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String searchQ = "";
                if (query != null && query.contains("search=")) {
                    searchQ = URLDecoder.decode(query.split("search=")[1].split("&")[0], StandardCharsets.UTF_8);
                }

                List<Map<String, String>> staff = adminDAO.searchStaff(searchQ);
                StringBuilder json = new StringBuilder("[");
                for (int i = 0; i < staff.size(); i++) {
                    Map<String, String> s = staff.get(i);
                    json.append("{");
                    json.append("\"employeeCode\":\"").append(escape(s.get("employeeCode"))).append("\",");
                    json.append("\"staffId\":\"").append(escape(s.get("employeeCode"))).append("\",");
                    json.append("\"name\":\"").append(escape(s.get("name"))).append("\",");
                    json.append("\"fullName\":\"").append(escape(s.get("name"))).append("\",");
                    json.append("\"email\":\"").append(escape(s.get("email"))).append("\",");
                    json.append("\"role\":\"").append(escape(s.get("role"))).append("\",");
                    json.append("\"phone\":\"").append(escape(s.get("phone"))).append("\",");
                    json.append("\"mobile\":\"").append(escape(s.get("phone"))).append("\",");
                    json.append("\"department\":\"").append(escape(s.get("department"))).append("\",");
                    json.append("\"designation\":\"").append(escape(s.get("designation"))).append("\",");
                    json.append("\"qualification\":\"").append(escape(s.get("qualification"))).append("\",");
                    json.append("\"experience\":\"").append(escape(s.get("experience"))).append("\",");
                    json.append("\"status\":\"").append(escape(s.get("status"))).append("\",");
                    json.append("\"joiningDate\":\"").append(escape(s.get("joiningDate"))).append("\",");
                    json.append("\"bloodGroup\":\"").append(escape(s.get("bloodGroup"))).append("\",");
                    json.append("\"emergencyContact\":\"").append(escape(s.get("emergencyContact"))).append("\",");
                    json.append("\"validity\":\"").append(escape(s.get("validity"))).append("\"");
                    json.append("}").append(i < staff.size() - 1 ? "," : "");
                }
                json.append("]");
                send(exchange, 200, "application/json", json.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> data = parseJsonFlat(body);

                Staff s = new Staff();
                String code = data.getOrDefault("employeeCode", data.getOrDefault("staffId", ""));
                if (code.isEmpty() || !code.startsWith("EMP-")) {
                    code = staffDAO.generateNextEmployeeCode();
                }
                s.setEmployeeCode(code);
                s.setRole(data.getOrDefault("role", "Doctor"));
                s.setFullName(data.getOrDefault("name", data.getOrDefault("fullName", "Staff Member")));
                s.setEmail(data.getOrDefault("email", "staff." + code.toLowerCase() + "@niramaya.health"));
                s.setMobile(data.getOrDefault("phone", data.getOrDefault("mobile", "+91 98765 43210")));
                s.setDepartment(data.getOrDefault("department", "General"));
                s.setDesignation(data.getOrDefault("designation", s.getRole()));
                s.setQualification(data.getOrDefault("qualification", "Degree / Certification"));
                s.setExperience(data.getOrDefault("experience", "5 Yrs"));
                s.setStatus(data.getOrDefault("status", "Active"));
                s.setJoiningDate(data.getOrDefault("joiningDate", "2026-01-15"));
                s.setBloodGroup(data.getOrDefault("bloodGroup", "O+"));
                s.setEmergencyContact(data.getOrDefault("emergencyContact", "+91 98765 43210"));

                boolean ok = staffDAO.addStaff(s);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"employeeCode\":\"%s\"}", ok, escape(s.getEmployeeCode())));

            } else if ("PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> data = parseJsonFlat(body);
                String code = data.getOrDefault("employeeCode", data.getOrDefault("staffId", ""));
                String status = data.getOrDefault("status", "Active");

                boolean ok = staffDAO.updateStatus(code, status);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"employeeCode\":\"%s\",\"status\":\"%s\"}", ok, escape(code), escape(status)));

            } else if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String staffId = "";
                if (query != null && (query.contains("staffId=") || query.contains("employeeCode="))) {
                    if (query.contains("employeeCode=")) {
                        staffId = query.split("employeeCode=")[1].split("&")[0];
                    } else {
                        staffId = query.split("staffId=")[1].split("&")[0];
                    }
                }
                boolean ok = staffDAO.deleteStaff(staffId);
                send(exchange, 200, "application/json", "{\"success\":" + ok + "}");
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    // GET /api/staff/profile?code=EMP-000001 or ?email=doctor@niramaya.health
    static class StaffProfileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            String codeOrEmail = "EMP-000001";
            String roleFilter = "";

            if (query != null) {
                for (String param : query.split("&")) {
                    String[] pair = param.split("=");
                    if (pair.length == 2) {
                        if ("code".equalsIgnoreCase(pair[0]) || "email".equalsIgnoreCase(pair[0]) || "id".equalsIgnoreCase(pair[0])) {
                            codeOrEmail = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                        } else if ("role".equalsIgnoreCase(pair[0])) {
                            roleFilter = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                        }
                    }
                }
            }

            Staff s = staffDAO.getStaffByCodeOrEmail(codeOrEmail);

            // Fallback matching by role if exact code/email lookup not specified
            if (s == null && !roleFilter.isEmpty()) {
                List<Staff> list = staffDAO.getAllStaff();
                String rf = roleFilter.toLowerCase();
                s = list.stream().filter(st -> st.getRole().toLowerCase().contains(rf)).findFirst().orElse(null);
            }

            if (s == null) {
                s = staffDAO.getAllStaff().get(0); // Fallback to first staff
            }

            String json = String.format(
                "{\"success\":true,\"employeeCode\":\"%s\",\"role\":\"%s\",\"fullName\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"mobile\":\"%s\",\"phone\":\"%s\",\"department\":\"%s\",\"designation\":\"%s\",\"qualification\":\"%s\",\"experience\":\"%s\",\"status\":\"%s\",\"joiningDate\":\"%s\",\"bloodGroup\":\"%s\",\"emergencyContact\":\"%s\",\"validity\":\"%s\",\"medicalRegNo\":\"%s\",\"specialization\":\"%s\",\"consultationFee\":%.2f,\"licenseNo\":\"%s\",\"officeExtension\":\"%s\"}",
                escape(s.getEmployeeCode()), escape(s.getRole()), escape(s.getFullName()), escape(s.getFullName()),
                escape(s.getEmail()), escape(s.getMobile()), escape(s.getMobile()), escape(s.getDepartment()),
                escape(s.getDesignation() != null ? s.getDesignation() : s.getRole()),
                escape(s.getQualification() != null ? s.getQualification() : "MD / MBBS"),
                escape(s.getExperience() != null ? s.getExperience() : "10 Yrs"),
                escape(s.getStatus()), escape(s.getJoiningDate() != null ? s.getJoiningDate() : "2021-03-15"),
                escape(s.getBloodGroup() != null ? s.getBloodGroup() : "O+"),
                escape(s.getEmergencyContact() != null ? s.getEmergencyContact() : "+91 98765 43210"),
                escape(s.getValidity() != null ? s.getValidity() : "31-DEC-2028"),
                escape(s.getMedicalRegNo() != null ? s.getMedicalRegNo() : "MCI-2012-89412"),
                escape(s.getSpecialization() != null ? s.getSpecialization() : s.getDepartment()),
                s.getConsultationFee() > 0 ? s.getConsultationFee() : 800.0,
                escape(s.getLicenseNo() != null ? s.getLicenseNo() : "PHARM-DL-2020-90812"),
                escape(s.getOfficeExtension() != null ? s.getOfficeExtension() : "Ext: 1004")
            );

            send(exchange, 200, "application/json", json);
        }
    }

    // GET & POST /api/account/settings - read and save the signed-in user's own profile and password
    static class AccountSettingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo s = getSession(exchange);
            if (s == null) {
                send(exchange, 401, "application/json", "{\"success\":false,\"authRequired\":true,\"message\":\"Please sign in to continue.\"}");
                return;
            }
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                Map<String, String> p = loadAccountProfile(s);
                send(exchange, 200, "application/json", buildAccountProfileJson(p, true, "Loaded"));
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> data = parseJsonFlat(body);
                String error = saveAccountProfile(s, data);
                if (error != null) {
                    send(exchange, 200, "application/json", "{\"success\":false,\"message\":\"" + escape(error) + "\"}");
                    return;
                }
                send(exchange, 200, "application/json", buildAccountProfileJson(loadAccountProfile(s), true, "Profile updated successfully."));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    private static void setAccountField(Map<String, String> map, String key, String value) {
        if (value != null && !value.trim().isEmpty()) map.put(key, value.trim());
    }

    private static Map<String, String> loadAccountProfile(SessionInfo s) {
        Map<String, String> p = new LinkedHashMap<>();
        String role = normalizeRoleName(s.role);
        String email = s.email == null ? "" : s.email.trim();
        String uid = s.userId == null ? "" : s.userId.trim();
        p.put("role", role);
        p.put("email", email);
        p.put("userId", uid);
        p.put("name", s.name == null ? "" : s.name);
        p.put("phone", "");
        p.put("gender", "");
        p.put("age", "");
        p.put("bloodGroup", "");
        p.put("department", "");
        p.put("shift", "");
        try (Connection conn = DBConnection.getConnection()) {
            if ("patient".equals(role)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM patients WHERE LOWER(email)=LOWER(?) OR patient_id=?")) {
                    ps.setString(1, email); ps.setString(2, uid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            setAccountField(p, "name", rs.getString("name"));
                            setAccountField(p, "phone", rs.getString("phone"));
                            setAccountField(p, "gender", rs.getString("gender"));
                            setAccountField(p, "age", rs.getString("age"));
                            setAccountField(p, "bloodGroup", rs.getString("blood_group"));
                        }
                    }
                }
            } else if ("doctor".equals(role)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM doctors WHERE LOWER(email)=LOWER(?) OR doctor_id=?")) {
                    ps.setString(1, email); ps.setString(2, uid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            setAccountField(p, "name", rs.getString("name"));
                            setAccountField(p, "phone", rs.getString("phone"));
                            setAccountField(p, "gender", rs.getString("gender"));
                            setAccountField(p, "age", rs.getString("age"));
                        }
                    }
                }
            } else if ("nurse".equals(role)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM nurses WHERE LOWER(email)=LOWER(?) OR nurse_id=?")) {
                    ps.setString(1, email); ps.setString(2, uid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            setAccountField(p, "name", rs.getString("name"));
                            setAccountField(p, "phone", rs.getString("phone"));
                            setAccountField(p, "gender", rs.getString("gender"));
                            setAccountField(p, "department", rs.getString("department"));
                            setAccountField(p, "shift", rs.getString("shift"));
                        }
                    }
                }
            } else if ("pharmacy".equals(role)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM pharmacy_staff WHERE LOWER(email)=LOWER(?) OR staff_id=?")) {
                    ps.setString(1, email); ps.setString(2, uid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            setAccountField(p, "name", rs.getString("name"));
                            setAccountField(p, "phone", rs.getString("phone"));
                            setAccountField(p, "gender", rs.getString("gender"));
                            setAccountField(p, "age", rs.getString("age"));
                        }
                    }
                }
            } else if ("technician".equals(role)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM lab_technicians WHERE LOWER(email)=LOWER(?) OR technician_id=?")) {
                    ps.setString(1, email); ps.setString(2, uid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            setAccountField(p, "name", rs.getString("name"));
                            setAccountField(p, "phone", rs.getString("phone"));
                            setAccountField(p, "gender", rs.getString("gender"));
                            setAccountField(p, "age", rs.getString("age"));
                        }
                    }
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM staff WHERE LOWER(email)=LOWER(?) OR employee_code=?")) {
                    ps.setString(1, email); ps.setString(2, uid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            setAccountField(p, "name", rs.getString("full_name"));
                            setAccountField(p, "phone", rs.getString("mobile"));
                            try { setAccountField(p, "gender", rs.getString("gender")); } catch (Exception ignored) {}
                            setAccountField(p, "department", rs.getString("department"));
                        }
                    }
                }
            }
            // The users table is the shared login identity, so keep name and phone in sync with it.
            try (PreparedStatement ps = conn.prepareStatement("SELECT name, phone FROM users WHERE LOWER(email)=LOWER(?)")) {
                ps.setString(1, email);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        setAccountField(p, "name", rs.getString("name"));
                        setAccountField(p, "phone", rs.getString("phone"));
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("AccountSettings load error: " + e.getMessage());
        }
        return p;
    }

    private static void addAccountSet(List<String> sets, List<Object> vals, String column, String value) {
        if (value != null && !value.trim().isEmpty()) {
            sets.add(column + "=?");
            vals.add(value.trim());
        }
    }

    private static int executeAccountUpdate(Connection conn, String sql, List<Object> vals, String email, String uid) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            for (Object v : vals) ps.setObject(idx++, v);
            ps.setString(idx++, email);
            ps.setString(idx, uid);
            return ps.executeUpdate();
        }
    }

    private static String loadStoredAccountPassword(Connection conn, String role, String email, String uid) {
        String sql;
        if ("patient".equals(role)) {
            sql = "SELECT password FROM users WHERE LOWER(email)=LOWER(?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, email);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString(1) == null ? "" : rs.getString(1);
                }
            } catch (Exception ignored) {}
            return "";
        } else if ("doctor".equals(role)) {
            sql = "SELECT password FROM doctors WHERE LOWER(email)=LOWER(?) OR doctor_id=?";
        } else if ("nurse".equals(role)) {
            sql = "SELECT password FROM nurses WHERE LOWER(email)=LOWER(?) OR nurse_id=?";
        } else if ("pharmacy".equals(role)) {
            sql = "SELECT password FROM pharmacy_staff WHERE LOWER(email)=LOWER(?) OR staff_id=?";
        } else if ("technician".equals(role)) {
            sql = "SELECT password FROM lab_technicians WHERE LOWER(email)=LOWER(?) OR technician_id=?";
        } else {
            sql = "SELECT password FROM staff WHERE LOWER(email)=LOWER(?) OR employee_code=?";
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, email); ps.setString(2, uid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String p = rs.getString(1);
                    if (p != null && !p.isEmpty()) return p;
                }
            }
        } catch (Exception ignored) {}
        try (PreparedStatement ps = conn.prepareStatement("SELECT password FROM users WHERE LOWER(email)=LOWER(?)")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString(1) == null ? "" : rs.getString(1);
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static String saveAccountProfile(SessionInfo s, Map<String, String> data) {
        String role = normalizeRoleName(s.role);
        String email = s.email == null ? "" : s.email.trim();
        String uid = s.userId == null ? "" : s.userId.trim();
        String name = data.getOrDefault("name", data.getOrDefault("fullName", "")).trim();
        String phone = data.getOrDefault("phone", data.getOrDefault("mobile", "")).trim();
        String gender = data.getOrDefault("gender", "").trim();
        String age = data.getOrDefault("age", "").trim();
        String blood = data.getOrDefault("bloodGroup", data.getOrDefault("blood", "")).trim();
        String dept = data.getOrDefault("department", data.getOrDefault("dept", "")).trim();
        String shift = data.getOrDefault("shift", "").trim();
        String currentPassword = data.getOrDefault("currentPassword", data.getOrDefault("currentPass", ""));
        String newPassword = data.getOrDefault("newPassword", data.getOrDefault("newPass", ""));
        String newHash = null;
        if (newPassword != null && !newPassword.isEmpty() && newPassword.length() < 6) {
            return "New password must be at least 6 characters.";
        }
        try (Connection conn = DBConnection.getConnection()) {
            if (newPassword != null && !newPassword.isEmpty()) {
                String stored = loadStoredAccountPassword(conn, role, email, uid);
                if (!PasswordUtil.verify(currentPassword, stored)) {
                    return "Current password is incorrect.";
                }
                newHash = PasswordUtil.hash(newPassword);
            }
            String nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            List<String> sets = new ArrayList<>();
            List<Object> vals = new ArrayList<>();
            String table = null;
            if ("patient".equals(role)) {
                table = "patients";
                addAccountSet(sets, vals, "name", name);
                addAccountSet(sets, vals, "phone", phone);
                addAccountSet(sets, vals, "gender", gender);
                if (!age.isEmpty()) { sets.add("age=?"); vals.add(tryParseInt(age, 0)); }
                addAccountSet(sets, vals, "blood_group", blood);
            } else if ("doctor".equals(role)) {
                table = "doctors";
                addAccountSet(sets, vals, "name", name);
                addAccountSet(sets, vals, "doctor_name", name);
                addAccountSet(sets, vals, "phone", phone);
                addAccountSet(sets, vals, "phone_number", phone);
                addAccountSet(sets, vals, "gender", gender);
                if (!age.isEmpty()) { sets.add("age=?"); vals.add(tryParseInt(age, 0)); }
            } else if ("nurse".equals(role)) {
                table = "nurses";
                addAccountSet(sets, vals, "name", name);
                addAccountSet(sets, vals, "full_name", name);
                addAccountSet(sets, vals, "gender", gender);
                addAccountSet(sets, vals, "phone", phone);
                addAccountSet(sets, vals, "phone_number", phone);
                addAccountSet(sets, vals, "department", dept);
                addAccountSet(sets, vals, "shift", shift);
                sets.add("updated_at=?"); vals.add(nowStr);
            } else if ("pharmacy".equals(role)) {
                table = "pharmacy_staff";
                addAccountSet(sets, vals, "name", name);
                addAccountSet(sets, vals, "phone", phone);
                addAccountSet(sets, vals, "gender", gender);
                if (!age.isEmpty()) { sets.add("age=?"); vals.add(tryParseInt(age, 0)); }
            } else if ("technician".equals(role)) {
                table = "lab_technicians";
                addAccountSet(sets, vals, "name", name);
                addAccountSet(sets, vals, "phone", phone);
                addAccountSet(sets, vals, "gender", gender);
                if (!age.isEmpty()) { sets.add("age=?"); vals.add(tryParseInt(age, 0)); }
            } else {
                table = "staff";
                addAccountSet(sets, vals, "full_name", name);
                addAccountSet(sets, vals, "mobile", phone);
                addAccountSet(sets, vals, "gender", gender);
                addAccountSet(sets, vals, "department", dept);
                sets.add("updated_at=?"); vals.add(nowStr);
            }
            if (newHash != null && !"patient".equals(role)) {
                sets.add("password=?");
                vals.add(newHash);
            }
            if (!sets.isEmpty()) {
                String where;
                if ("patient".equals(role)) where = " WHERE LOWER(email)=LOWER(?) OR patient_id=?";
                else if ("doctor".equals(role)) where = " WHERE LOWER(email)=LOWER(?) OR doctor_id=?";
                else if ("nurse".equals(role)) where = " WHERE LOWER(email)=LOWER(?) OR nurse_id=?";
                else if ("pharmacy".equals(role)) where = " WHERE LOWER(email)=LOWER(?) OR staff_id=?";
                else if ("technician".equals(role)) where = " WHERE LOWER(email)=LOWER(?) OR technician_id=?";
                else where = " WHERE LOWER(email)=LOWER(?) OR employee_code=?";
                executeAccountUpdate(conn, "UPDATE " + table + " SET " + String.join(", ", sets) + where, vals, email, uid);
            }

            // Keep the shared users table in sync for login and password changes
            List<String> uSets = new ArrayList<>();
            List<Object> uVals = new ArrayList<>();
            addAccountSet(uSets, uVals, "name", name);
            addAccountSet(uSets, uVals, "phone", phone);
            if (newHash != null) { uSets.add("password=?"); uVals.add(newHash); }
            if (!uSets.isEmpty()) {
                int uCount = executeAccountUpdate(conn, "UPDATE users SET " + String.join(", ", uSets) + " WHERE LOWER(email)=LOWER(?) OR email=?", uVals, email, email);
                if (uCount == 0 && "patient".equals(role) && newHash != null) {
                    try (PreparedStatement ins = conn.prepareStatement(
                            "INSERT INTO users (email, password, role, name, phone) VALUES (?, ?, 'patient', ?, ?) ON CONFLICT (email) DO UPDATE SET password = EXCLUDED.password, name = EXCLUDED.name, phone = EXCLUDED.phone")) {
                        ins.setString(1, email);
                        ins.setString(2, newHash);
                        ins.setString(3, name);
                        ins.setString(4, phone);
                        ins.executeUpdate();
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            System.err.println("AccountSettings save error: " + e.getMessage());
            return "Could not save profile. Please try again.";
        }
        if (!name.isEmpty()) {
            for (Map.Entry<String, SessionInfo> e : SESSIONS.entrySet()) {
                if (e.getValue() == s) {
                    e.setValue(new SessionInfo(s.email, s.role, name, s.userId));
                }
            }
        }
        return null;
    }

    private static String buildAccountProfileJson(Map<String, String> p, boolean success, String message) {
        return String.format(
                "{\"success\":%b,\"message\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"gender\":\"%s\",\"age\":\"%s\",\"bloodGroup\":\"%s\",\"department\":\"%s\",\"shift\":\"%s\",\"role\":\"%s\",\"userId\":\"%s\"}",
                success, escape(message), escape(p.get("name")), escape(p.get("email")), escape(p.get("phone")),
                escape(p.get("gender")), escape(p.get("age")), escape(p.get("bloodGroup")),
                escape(p.get("department")), escape(p.get("shift")), escape(p.get("role")), escape(p.get("userId")));
    }

    static class AdminDepartmentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<Map<String, String>> depts = adminDAO.getAllDepartments();
                StringBuilder json = new StringBuilder("[");
                for (int i = 0; i < depts.size(); i++) {
                    Map<String, String> d = depts.get(i);
                    json.append("{");
                    json.append("\"deptId\":\"").append(escape(d.get("deptId"))).append("\",");
                    json.append("\"deptName\":\"").append(escape(d.get("deptName"))).append("\",");
                    json.append("\"headDoctor\":\"").append(escape(d.get("headDoctor"))).append("\",");
                    json.append("\"totalDoctors\":").append(d.get("totalDoctors")).append(",");
                    json.append("\"totalPatients\":").append(d.get("totalPatients"));
                    json.append("}").append(i < depts.size() - 1 ? "," : "");
                }
                json.append("]");
                send(exchange, 200, "application/json", json.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> data = parseJsonFlat(body);
                boolean ok = adminDAO.addDepartment(
                        data.getOrDefault("deptId", "DEP" + System.currentTimeMillis() % 1000),
                        data.getOrDefault("deptName", "General"),
                        data.getOrDefault("headDoctor", "Dr. Specialist"));
                send(exchange, 200, "application/json", "{\"success\":" + ok + "}");
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    private static String hospitalSettingsJson(Map<String, String> settings) {
        StringBuilder json = new StringBuilder("{");
        int idx = 0;
        for (Map.Entry<String, String> entry : settings.entrySet()) {
            json.append("\"").append(escape(entry.getKey())).append("\":\"")
                    .append(escape(entry.getValue() == null ? "" : entry.getValue())).append("\"");
            if (++idx < settings.size())
                json.append(",");
        }
        json.append("}");
        return json.toString();
    }

    // Read-only hospital settings for signed-in portals (receipt headers, letterheads).
    static class HospitalSettingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            send(exchange, 200, "application/json", hospitalSettingsJson(adminDAO.getHospitalSettings()));
        }
    }

    static class PublicSettingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            send(exchange, 200, "application/json", hospitalSettingsJson(adminDAO.getHospitalSettings()));
        }
    }

    static class AdminSettingsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                Map<String, String> settings = adminDAO.getHospitalSettings();
                send(exchange, 200, "application/json", hospitalSettingsJson(settings));
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> data = parseJsonFlat(body);
                for (Map.Entry<String, String> entry : data.entrySet()) {
                    adminDAO.updateHospitalSetting(entry.getKey(), entry.getValue());
                }
                send(exchange, 200, "application/json", "{\"success\":true}");
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    private static String formatSystemNotificationsJson(List<Map<String, String>> notifs) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < notifs.size(); i++) {
            Map<String, String> n = notifs.get(i);
            json.append("{");
            json.append("\"id\":\"").append(escape(n.get("id"))).append("\",");
            json.append("\"title\":\"").append(escape(n.get("title"))).append("\",");
            json.append("\"message\":\"").append(escape(n.get("message"))).append("\",");
            json.append("\"type\":\"").append(escape(n.get("type"))).append("\",");
            json.append("\"timestamp\":\"").append(escape(n.get("timestamp"))).append("\",");
            json.append("\"isRead\":").append(n.get("isRead"));
            json.append("}").append(i < notifs.size() - 1 ? "," : "");
        }
        json.append("]");
        return json.toString();
    }

    static class AdminNotificationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<Map<String, String>> notifs = notificationManager.getAllNotifications();
                send(exchange, 200, "application/json", formatSystemNotificationsJson(notifs));
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                notificationManager.markAllRead();
                send(exchange, 200, "application/json", "{\"success\":true}");
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    // GET & POST /api/pharmacy/notifications (inventory alerts for the Pharmacy dashboard)
    static class PharmacyNotificationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<Map<String, String>> notifs = notificationManager.getNotificationsByTypes("LOW_STOCK", "INVENTORY_APPROVAL");
                send(exchange, 200, "application/json", formatSystemNotificationsJson(notifs));
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                notificationManager.markReadByTypes("LOW_STOCK", "INVENTORY_APPROVAL");
                send(exchange, 200, "application/json", "{\"success\":true}");
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    // GET /api/patient/notifications?patientId=...
    static class PatientNotificationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                SessionInfo notifSession = getSession(exchange);
                String patientId = ownPatientId(notifSession);

                if (patientId == null || patientId.trim().isEmpty()) {
                    send(exchange, 200, "application/json", "[]");
                    return;
                }

                List<Map<String, String>> notifs = notificationManager.getPatientNotifications(patientId.trim());
                StringBuilder json = new StringBuilder("[");
                for (int i = 0; i < notifs.size(); i++) {
                    Map<String, String> n = notifs.get(i);
                    json.append("{");
                    json.append("\"id\":\"").append(escape(n.get("id"))).append("\",");
                    json.append("\"patientId\":\"").append(escape(n.get("patientId"))).append("\",");
                    json.append("\"title\":\"").append(escape(n.get("title"))).append("\",");
                    json.append("\"message\":\"").append(escape(n.get("message"))).append("\",");
                    json.append("\"type\":\"").append(escape(n.get("type"))).append("\",");
                    json.append("\"timestamp\":\"").append(escape(n.get("timestamp"))).append("\",");
                    json.append("\"isRead\":").append(n.get("isRead"));
                    json.append("}").append(i < notifs.size() - 1 ? "," : "");
                }
                json.append("]");
                send(exchange, 200, "application/json", json.toString());
            } else {
                send(exchange, 405, "text/plain", "Method Not Allowed");
            }
        }
    }

    // TELEMEDICINE HANDLERS

    // GET & POST /api/telemedicine/consultations
    static class TelemedicineConsultationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String patientId = query != null && query.contains("patientId=")
                        ? query.split("patientId=")[1].split("&")[0]
                        : "";
                String doctorId = query != null && query.contains("doctorId=")
                        ? query.split("doctorId=")[1].split("&")[0]
                        : "";
                SessionInfo consultSession = getSession(exchange);
                if (isPatient(consultSession)) {
                    patientId = ownPatientId(consultSession);
                    doctorId = "";
                } else if (consultSession != null && "doctor".equals(normalizeRoleName(consultSession.role))) {
                    doctorId = ownPatientId(consultSession);
                    patientId = "";
                }

                List<OnlineConsultation> list = new ArrayList<>();
                if (!patientId.isEmpty()) {
                    list = onlineConsultationDAO.getConsultationsByPatient(patientId);
                } else if (!doctorId.isEmpty()) {
                    list = onlineConsultationDAO.getConsultationsByDoctor(doctorId);
                }

                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    OnlineConsultation c = list.get(i);
                    sb.append(String.format(
                            "{\"consultationId\":\"%s\",\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"%s\",\"meetingId\":\"%s\",\"meetingRoom\":\"%s\",\"meetingLink\":\"%s\",\"appointmentToken\":\"%s\",\"meetingPassword\":\"%s\",\"consultationType\":\"%s\",\"meetingStatus\":\"%s\",\"meetingDate\":\"%s\",\"meetingTime\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\",\"totalMinutes\":%d,\"createdAt\":\"%s\"}",
                            escape(c.getConsultationId()), escape(c.getAppointmentId()), escape(c.getPatientId()),
                            escape(c.getDoctorId()),
                            escape(c.getDoctorName()), escape(c.getDepartment()), escape(c.getMeetingId()),
                            escape(c.getMeetingRoom()),
                            escape(c.getMeetingLink()), escape(c.getAppointmentToken()), escape(c.getMeetingPassword()),
                            escape(c.getConsultationType()), escape(c.getMeetingStatus()), escape(c.getMeetingDate()),
                            escape(c.getMeetingTime()), escape(c.getStartTime()), escape(c.getEndTime()),
                            c.getTotalMinutes(), escape(c.getCreatedAt())));
                    if (i < list.size() - 1)
                        sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                String meetingId = fields.getOrDefault("meetingId", "");
                String status = fields.getOrDefault("meetingStatus", "Ongoing");
                OnlineConsultation consult = onlineConsultationDAO.getConsultationByMeetingId(meetingId);
                SessionInfo consultPostSession = getSession(exchange);
                if (consult == null || !consultationAssignedToSession(consult, consultPostSession)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You are not assigned to this consultation.\"}");
                    return;
                }

                boolean ok = onlineConsultationDAO.updateMeetingStatus(meetingId, status);
                send(exchange, 200, "application/json",
                        String.format("{\"success\":%b,\"meetingId\":\"%s\",\"meetingStatus\":\"%s\"}", ok,
                                escape(meetingId), escape(status)));
            }
        }
    }

    public static String formatScheduledTime(String dateStr, String timeStr, int offsetMinutes) {
        try {
            java.text.SimpleDateFormat dateFormat = new java.text.SimpleDateFormat("yyyy-MM-dd");
            String today = dateFormat.format(new Date());
            String d = dateStr;
            if (d == null || d.isEmpty() || "Today".equalsIgnoreCase(d)) {
                d = today;
            } else if ("Tomorrow".equalsIgnoreCase(d)) {
                d = dateFormat.format(new Date(System.currentTimeMillis() + 86400000L));
            }

            java.text.SimpleDateFormat parseFormat = new java.text.SimpleDateFormat("yyyy-MM-dd hh:mm a");
            java.util.Date parsedDate = parseFormat.parse(d + " " + timeStr);
            if (offsetMinutes != 0) {
                parsedDate = new java.util.Date(parsedDate.getTime() + (offsetMinutes * 60 * 1000L));
            }
            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(parsedDate);
        } catch (Exception e) {
            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(System.currentTimeMillis() + (offsetMinutes * 60 * 1000L)));
        }
    }

    // GET & POST /api/telemedicine/meeting
    static class TelemedicineMeetingHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String meetingId = query != null && query.contains("meetingId=")
                        ? query.split("meetingId=")[1].split("&")[0]
                        : "";

                OnlineConsultation c = onlineConsultationDAO.getConsultationByMeetingId(meetingId);
                SessionInfo meetingSession = getSession(exchange);

                if (c == null) {
                    send(exchange, 200, "application/json", "{\"success\":false,\"canJoin\":false,\"joinMessage\":\"Online consultation room not found or link has expired.\"}");
                    return;
                }
                if (!consultationAssignedToSession(c, meetingSession)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"canJoin\":false,\"joinMessage\":\"Access Denied: You are not assigned to this online consultation.\"}");
                    return;
                }

                // Check temporal and participant access control
                boolean canJoin = true;
                String joinMessage = "Meeting link active.";
                String status = c.getMeetingStatus() != null ? c.getMeetingStatus() : "Scheduled";

                if ("Completed".equalsIgnoreCase(status)) {
                    canJoin = false;
                    joinMessage = "This consultation has already been completed.";
                } else if ("Cancelled".equalsIgnoreCase(status)) {
                    canJoin = false;
                    joinMessage = "This consultation has been cancelled.";
                } else if ("Expired".equalsIgnoreCase(status)) {
                    canJoin = false;
                    joinMessage = "This meeting link has expired.";
                } else {
                    String schedStartStr = c.getScheduledStart();
                    if (schedStartStr != null && !schedStartStr.isEmpty()) {
                        try {
                            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                            long startMillis = sdf.parse(schedStartStr).getTime();
                            long nowMillis = System.currentTimeMillis();
                            if (nowMillis < startMillis - (15 * 60 * 1000L)) {
                                canJoin = false;
                                joinMessage = "This meeting link will be accessible 15 minutes before the scheduled time.";
                            }
                        } catch (Exception ignored) {}
                    }
                }

                String json = String.format(
                        "{\"success\":true,\"canJoin\":%b,\"joinMessage\":\"%s\",\"consultationId\":\"%s\",\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"%s\",\"meetingId\":\"%s\",\"meetingRoom\":\"%s\",\"meetingLink\":\"%s\",\"appointmentToken\":\"%s\",\"meetingPassword\":\"%s\",\"consultationType\":\"%s\",\"meetingStatus\":\"%s\",\"meetingDate\":\"%s\",\"meetingTime\":\"%s\",\"scheduledStart\":\"%s\",\"scheduledEnd\":\"%s\",\"actualStart\":\"%s\",\"actualEnd\":\"%s\",\"patientJoinTime\":\"%s\",\"doctorJoinTime\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\",\"totalMinutes\":%d}",
                        canJoin, escape(joinMessage),
                        escape(c.getConsultationId()), escape(c.getAppointmentId()), escape(c.getPatientId()),
                        escape(c.getDoctorId()), escape(c.getDoctorName()), escape(c.getDepartment()), escape(c.getMeetingId()),
                        escape(c.getMeetingRoom()), escape(c.getMeetingLink()), escape(c.getAppointmentToken()), escape(c.getMeetingPassword()),
                        escape(c.getConsultationType()), escape(c.getMeetingStatus()), escape(c.getMeetingDate()),
                        escape(c.getMeetingTime()), escape(c.getScheduledStart()), escape(c.getScheduledEnd()),
                        escape(c.getActualStart()), escape(c.getActualEnd()), escape(c.getPatientJoinTime()), escape(c.getDoctorJoinTime()),
                        escape(c.getStartTime()), escape(c.getEndTime()), c.getTotalMinutes());
                send(exchange, 200, "application/json", json);
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                String meetingId = fields.getOrDefault("meetingId", "");
                String action = fields.getOrDefault("action", "end");
                OnlineConsultation meetingActionConsult = onlineConsultationDAO.getConsultationByMeetingId(meetingId);
                SessionInfo actionSession = getSession(exchange);
                if (meetingActionConsult == null || !consultationAssignedToSession(meetingActionConsult, actionSession)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You are not assigned to this consultation.\"}");
                    return;
                }
                String actionRole = normalizeRoleName(actionSession.role);
                if ("patient".equals(actionRole) && !"patient_join".equalsIgnoreCase(action)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"Patients can only join their own consultation.\"}");
                    return;
                }
                if ("doctor".equals(actionRole) && "patient_join".equalsIgnoreCase(action)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"This action is only for the patient.\"}");
                    return;
                }

                if ("start".equalsIgnoreCase(action)) {
                    boolean ok = onlineConsultationDAO.startConsultation(meetingId);
                    send(exchange, 200, "application/json", String.format(
                            "{\"success\":%b,\"meetingStatus\":\"In Progress\",\"message\":\"Consultation started by doctor.\"}", ok));
                } else if ("patient_join".equalsIgnoreCase(action)) {
                    boolean ok = onlineConsultationDAO.logPatientJoin(meetingId);
                    send(exchange, 200, "application/json", String.format(
                            "{\"success\":%b,\"message\":\"Patient joined room.\"}", ok));
                } else if ("end".equalsIgnoreCase(action)) {
                    String startTime = fields.getOrDefault("startTime", "10:30 AM");
                    String endTime = fields.getOrDefault("endTime",
                            new java.text.SimpleDateFormat("hh:mm a").format(new Date()));
                    int minutes = tryParseInt(fields.getOrDefault("totalMinutes", "15"), 15);

                    boolean ok = onlineConsultationDAO.endConsultation(meetingId, startTime, endTime, minutes);
                    send(exchange, 200, "application/json", String.format(
                            "{\"success\":%b,\"meetingStatus\":\"Completed\",\"totalMinutes\":%d}", ok, minutes));
                } else if ("cancel".equalsIgnoreCase(action)) {
                    boolean ok = onlineConsultationDAO.updateMeetingStatus(meetingId, "Cancelled");
                    send(exchange, 200, "application/json", String.format(
                            "{\"success\":%b,\"meetingStatus\":\"Cancelled\"}", ok));
                } else {
                    String status = fields.getOrDefault("status", "In Progress");
                    boolean ok = onlineConsultationDAO.updateMeetingStatus(meetingId, status);
                    send(exchange, 200, "application/json",
                            String.format("{\"success\":%b,\"meetingStatus\":\"%s\"}", ok, escape(status)));
                }
            }
        }
    }

    // GET & POST /api/telemedicine/notes
    static class TelemedicineNotesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String id = query != null && query.contains("id=") ? query.split("id=")[1].split("&")[0] : "";
                ConsultationNotes notes = onlineConsultationDAO.getConsultationNotes(id);

                if (notes == null) {
                    send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Consultation notes not found.\"}");
                    return;
                }
                SessionInfo noteGetSession = getSession(exchange);
                String noteRole = normalizeRoleName(noteGetSession.role);
                String noteUid = ownPatientId(noteGetSession);
                boolean noteOwner = ("patient".equals(noteRole) && noteUid.equalsIgnoreCase(notes.getPatientId()))
                        || ("doctor".equals(noteRole) && noteUid.equalsIgnoreCase(notes.getDoctorId()));
                if (!noteOwner) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only read notes for your own consultation.\"}");
                    return;
                }

                String json = String.format(
                        "{\"success\":true,\"noteId\":\"%s\",\"consultationId\":\"%s\",\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"doctorId\":\"%s\",\"consultationSummary\":\"%s\",\"diagnosis\":\"%s\",\"advice\":\"%s\",\"followUpDate\":\"%s\",\"medicalCertificateRequired\":\"%s\",\"createdAt\":\"%s\"}",
                        escape(notes.getNoteId()), escape(notes.getConsultationId()), escape(notes.getAppointmentId()),
                        escape(notes.getPatientId()), escape(notes.getDoctorId()),
                        escape(notes.getConsultationSummary()),
                        escape(notes.getDiagnosis()), escape(notes.getAdvice()), escape(notes.getFollowUpDate()),
                        escape(notes.getMedicalCertificateRequired()), escape(notes.getCreatedAt()));
                send(exchange, 200, "application/json", json);
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                SessionInfo notePostSession = getSession(exchange);
                String noteMeetingOrConsultationId = fields.getOrDefault("consultationId", "");
                OnlineConsultation noteConsult = noteMeetingOrConsultationId.isEmpty() ? null
                        : onlineConsultationDAO.getConsultationByMeetingId(noteMeetingOrConsultationId);
                if (noteConsult != null && !consultationAssignedToSession(noteConsult, notePostSession)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You are not assigned to this consultation.\"}");
                    return;
                }
                String notePatientId = noteConsult != null ? noteConsult.getPatientId() : fields.getOrDefault("patientId", "").trim();
                if (notePatientId.isEmpty() || !doctorHasPatient(notePostSession, notePatientId)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only add notes for your own patients.\"}");
                    return;
                }
                String noteId = "NOTE-" + (10000 + new Random().nextInt(90000));
                ConsultationNotes notes = new ConsultationNotes(
                        noteId,
                        noteConsult != null ? noteConsult.getConsultationId() : fields.getOrDefault("consultationId", ""),
                        noteConsult != null ? noteConsult.getAppointmentId() : fields.getOrDefault("appointmentId", ""),
                        notePatientId,
                        ownPatientId(notePostSession),
                        fields.getOrDefault("summary", "Online Consultation Summary"),
                        fields.getOrDefault("diagnosis", "Clinical Diagnosis"),
                        fields.getOrDefault("advice", "Rest and Take prescribed medications"),
                        fields.getOrDefault("followUpDate", "5 Days"),
                        fields.getOrDefault("medicalCertificateRequired", "No"),
                        new Date().toString());

                boolean ok = onlineConsultationDAO.saveConsultationNotes(notes);
                send(exchange, 200, "application/json",
                        String.format("{\"success\":%b,\"noteId\":\"%s\"}", ok, escape(noteId)));
            }
        }
    }

    // GET & POST /api/telemedicine/chat
    static class TelemedicineChatHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                String meetingId = query != null && query.contains("meetingId=")
                        ? query.split("meetingId=")[1].split("&")[0]
                        : "";
                OnlineConsultation chatConsult = onlineConsultationDAO.getConsultationByMeetingId(meetingId);
                SessionInfo chatGetSession = getSession(exchange);
                if (chatConsult == null || !consultationAssignedToSession(chatConsult, chatGetSession)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You are not assigned to this consultation.\"}");
                    return;
                }
                List<MeetingChat> list = onlineConsultationDAO.getChatMessages(meetingId);

                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    MeetingChat c = list.get(i);
                    sb.append(String.format(
                            "{\"chatId\":\"%s\",\"consultationId\":\"%s\",\"meetingId\":\"%s\",\"senderId\":\"%s\",\"senderName\":\"%s\",\"senderRole\":\"%s\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                            escape(c.getChatId()), escape(c.getConsultationId()), escape(c.getMeetingId()),
                            escape(c.getSenderId()),
                            escape(c.getSenderName()), escape(c.getSenderRole()), escape(c.getMessage()),
                            escape(c.getTimestamp())));
                    if (i < list.size() - 1)
                        sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);

                String chatMeetingId = fields.getOrDefault("meetingId", "");
                OnlineConsultation chatPostConsult = onlineConsultationDAO.getConsultationByMeetingId(chatMeetingId);
                SessionInfo chatPostSession = getSession(exchange);
                if (chatPostConsult == null || !consultationAssignedToSession(chatPostConsult, chatPostSession)) {
                    send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You are not assigned to this consultation.\"}");
                    return;
                }
                String chatId = "CHT-" + (10000 + new Random().nextInt(90000));
                MeetingChat chat = new MeetingChat(
                        chatId,
                        chatPostConsult.getConsultationId(),
                        chatMeetingId,
                        ownPatientId(chatPostSession),
                        chatPostSession.name,
                        "doctor".equals(normalizeRoleName(chatPostSession.role)) ? "Doctor" : "Patient",
                        fields.getOrDefault("message", "Hello! Welcome to the consultation."),
                        new java.text.SimpleDateFormat("HH:mm:ss").format(new Date()));

                boolean ok = onlineConsultationDAO.saveChatMessage(chat);
                send(exchange, 200, "application/json",
                        String.format("{\"success\":%b,\"chatId\":\"%s\"}", ok, escape(chatId)));
            }
        }
    }

    // POST /api/telemedicine/referral
    static class TelemedicineReferralHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            SessionInfo referralSession = getSession(exchange);
            String pId = fields.getOrDefault("patientId", "").trim();
            if (pId.isEmpty() || !doctorHasPatient(referralSession, pId)) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only refer your own patients.\"}");
                return;
            }
            String specialty = fields.getOrDefault("specialty", "Cardiology");
            String doctorName = fields.getOrDefault("doctorName", "Specialist Doctor");
            String apptId = "TK-REF-" + (10000 + new Random().nextInt(90000));

            Appointment appt = new Appointment(apptId, pId, "DOC-REF", doctorName, specialty, "Tomorrow", "10:00 AM",
                    "Confirmed", "Paid");
            boolean ok = appointmentDAO.createAppointment(appt);

            send(exchange, 200, "application/json",
                    String.format("{\"success\":%b,\"appointmentId\":\"%s\",\"department\":\"%s\"}", ok, escape(apptId),
                            escape(specialty)));
        }
    }

    // GET /api/telemedicine/patient-history
    static class TelemedicinePatientHistoryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String patientId = query != null && query.contains("patientId=")
                    ? query.split("patientId=")[1].split("&")[0]
                    : "";
            SessionInfo historySession = getSession(exchange);
            if (historySession == null) {
                send(exchange, 401, "application/json", "{\"success\":false,\"message\":\"Please sign in to continue.\"}");
                return;
            }
            if (isPatient(historySession)) {
                patientId = ownPatientId(historySession);
            } else if (!"doctor".equals(normalizeRoleName(historySession.role)) || !doctorHasPatient(historySession, patientId)) {
                send(exchange, 403, "application/json", "{\"success\":false,\"message\":\"You can only view records for your own patients.\"}");
                return;
            }

            List<Appointment> appts = patientId.isEmpty() ? new ArrayList<>() : appointmentDAO.getAppointmentsByPatient(patientId);
            List<Prescription> rxs = patientId.isEmpty() ? new ArrayList<>() : prescriptionDAO.getPrescriptionsByPatient(patientId);
            List<LabReport> labReports = patientId.isEmpty() ? new ArrayList<>() : labReportDAO.getReportsByPatient(patientId);
            List<PharmacyOrder> orders = patientId.isEmpty() ? new ArrayList<>() : pharmacyOrderDAO.getOrdersByPatient(patientId);

            String json = String.format(
                    "{\"patientId\":\"%s\",\"allergies\":%s,\"existingDiseases\":%s,\"totalAppointments\":%d,\"totalPrescriptions\":%d,\"totalLabReports\":%d,\"totalPharmacyOrders\":%d}",
                    escape(patientId),
                    patientId.isEmpty() ? "[]" : "[\"Penicillin\",\"Dust Mites\"]",
                    patientId.isEmpty() ? "[]" : "[\"Hypertension\",\"Type 2 Diabetes\"]",
                    appts.size(), rxs.size(), labReports.size(), orders.size());
            send(exchange, 200, "application/json", json);
        }
    }

    // POST /api/logout
    // GET /api/auth/session -> returns the signed-in session (401 when not signed in)
    static class SessionInfoHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo s = getSession(exchange);
            if (s == null) {
                send(exchange, 401, "application/json", "{\"success\":false,\"authRequired\":true,\"message\":\"Please sign in to continue.\"}");
                return;
            }
            String json = String.format(
                    "{\"success\":true,\"role\":\"%s\",\"name\":\"%s\",\"email\":\"%s\",\"userId\":\"%s\"}",
                    escape(s.role), escape(s.name), escape(s.email), escape(s.userId));
            send(exchange, 200, "application/json", json);
        }
    }

    static class LogoutHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                String userId = fields.getOrDefault("userId", "USER");
                String userName = fields.getOrDefault("userName", "User");
                String role = fields.getOrDefault("role", "User");
                String email = fields.getOrDefault("email", "");

                if ("doctor".equalsIgnoreCase(role)) {
                    doctorDAO.updateLastLogout(email.isEmpty() ? userId : email);
                }
                removeSession(exchange);
                activityLogDAO.logActivity(userId, userName, role, "AUTH", "User Logged Out", "Success", "127.0.0.1");
                send(exchange, 200, "application/json", "{\"success\":true,\"message\":\"Logged out successfully\"}");
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }



    // GET & POST /api/activity-logs
    static class ActivityLogsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                int limit = 100;
                String userId = null, role = null, module = null;

                if (query != null) {
                    for (String param : query.split("&")) {
                        String[] pair = param.split("=");
                        if (pair.length == 2) {
                            if ("limit".equalsIgnoreCase(pair[0])) {
                                try {
                                    limit = Integer.parseInt(pair[1]);
                                } catch (Exception ignored) {
                                }
                            } else if ("userId".equalsIgnoreCase(pair[0])) {
                                userId = pair[1];
                            } else if ("role".equalsIgnoreCase(pair[0])) {
                                role = pair[1];
                            } else if ("module".equalsIgnoreCase(pair[0])) {
                                module = pair[1];
                            }
                        }
                    }
                }

                List<ActivityLog> logs;
                if (userId != null && !userId.isEmpty()) {
                    logs = activityLogDAO.getLogsByUser(userId);
                } else if (role != null && !role.isEmpty()) {
                    logs = activityLogDAO.getLogsByRole(role);
                } else if (module != null && !module.isEmpty()) {
                    logs = activityLogDAO.getLogsByModule(module);
                } else {
                    logs = activityLogDAO.getAllLogs(limit);
                }

                StringBuilder sb = new StringBuilder("{\"success\":true,\"logs\":[");
                for (int i = 0; i < logs.size(); i++) {
                    ActivityLog l = logs.get(i);
                    sb.append(String.format(
                            "{\"logId\":\"%s\",\"userId\":\"%s\",\"userName\":\"%s\",\"role\":\"%s\",\"module\":\"%s\",\"action\":\"%s\",\"status\":\"%s\",\"ipAddress\":\"%s\",\"createdAt\":\"%s\"}",
                            escape(l.getLogId()), escape(l.getUserId()), escape(l.getUserName()), escape(l.getRole()),
                            escape(l.getModule()), escape(l.getAction()), escape(l.getStatus()),
                            escape(l.getIpAddress()), escape(l.getCreatedAt())));
                    if (i < logs.size() - 1)
                        sb.append(",");
                }
                sb.append("]}");
                send(exchange, 200, "application/json", sb.toString());

            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> fields = parseJsonFlat(body);
                String userId = fields.getOrDefault("userId", "USER");
                String userName = fields.getOrDefault("userName", "User");
                String role = fields.getOrDefault("role", "User");
                String module = fields.getOrDefault("module", "General");
                String action = fields.getOrDefault("action", "User Activity");
                String status = fields.getOrDefault("status", "Success");

                boolean ok = activityLogDAO.logActivity(userId, userName, role, module, action, status, "127.0.0.1");
                send(exchange, 200, "application/json", String.format("{\"success\":%b}", ok));
            }
        }
    }

    // GET /api/user-timestamps
    static class UserTimestampsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String userId = "PT100842";
            if (query != null && query.contains("userId=")) {
                userId = query.split("userId=")[1].split("&")[0];
            }

            Patient p = patientDAO.getPatientByIdOrEmail(userId);
            Doctor d = doctorDAO.getDoctorByIdOrEmail(userId);
            List<ActivityLog> logs = activityLogDAO.getLogsByUser(userId);

            StringBuilder sb = new StringBuilder("{");
            sb.append(String.format("\"userId\":\"%s\",", escape(userId)));
            if (p != null) {
                sb.append(
                        String.format("\"name\":\"%s\",\"email\":\"%s\",", escape(p.getName()), escape(p.getEmail())));
            } else if (d != null) {
                sb.append(String.format("\"name\":\"%s\",\"email\":\"%s\",", escape(d.getDoctorName()),
                        escape(d.getEmail())));
            } else {
                sb.append("\"name\":\"System User\",\"email\":\"user@niramaya.health\",");
            }
            sb.append("\"recentLogs\":[");
            for (int i = 0; i < Math.min(logs.size(), 10); i++) {
                ActivityLog l = logs.get(i);
                sb.append(String.format(
                        "{\"module\":\"%s\",\"action\":\"%s\",\"timestamp\":\"%s\",\"status\":\"%s\"}",
                        escape(l.getModule()), escape(l.getAction()), escape(l.getCreatedAt()), escape(l.getStatus())));
                if (i < Math.min(logs.size(), 10) - 1)
                    sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // --- DATABASE MANAGER CENTER HANDLERS ---
    static class AdminDbHealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Map<String, Object> health = databaseManagerDAO.getDatabaseHealth();
            Map<String, Object> stats = databaseManagerDAO.getDatabaseMonitorStats();

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":true,");
            sb.append("\"connected\":").append(health.get("connected")).append(",");
            sb.append("\"databaseName\":\"").append(escape(String.valueOf(health.get("databaseName")))).append("\",");
            sb.append("\"serverVersion\":\"").append(escape(String.valueOf(health.get("serverVersion")))).append("\",");
            sb.append("\"productName\":\"").append(escape(String.valueOf(health.get("productName")))).append("\",");
            sb.append("\"host\":\"").append(escape(String.valueOf(health.get("host")))).append("\",");
            sb.append("\"port\":\"").append(escape(String.valueOf(health.get("port")))).append("\",");
            sb.append("\"totalTables\":").append(health.get("totalTables")).append(",");
            sb.append("\"totalRecords\":").append(health.get("totalRecords")).append(",");
            sb.append("\"storageUsed\":\"").append(escape(String.valueOf(health.get("storageUsed")))).append("\",");
            sb.append("\"activeConnections\":").append(health.get("activeConnections")).append(",");
            sb.append("\"lastBackup\":\"").append(escape(String.valueOf(health.get("lastBackup")))).append("\",");

            sb.append("\"stats\":{");
            int count = 0;
            for (Map.Entry<String, Object> entry : stats.entrySet()) {
                sb.append("\"").append(escape(entry.getKey())).append("\":");
                if (entry.getValue() instanceof Number || entry.getValue() instanceof Boolean) {
                    sb.append(entry.getValue());
                } else {
                    sb.append("\"").append(escape(String.valueOf(entry.getValue()))).append("\"");
                }
                if (++count < stats.size()) sb.append(",");
            }
            sb.append("}}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    static class AdminDbTablesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            StringBuilder sb = new StringBuilder("{\"success\":true,\"tables\":[");
            List<Map<String, String>> tables = databaseManagerDAO.getAllTables();
            for (int i = 0; i < tables.size(); i++) {
                Map<String, String> t = tables.get(i);
                sb.append(String.format("{\"name\":\"%s\",\"label\":\"%s\",\"description\":\"%s\"}",
                        escape(t.get("name")), escape(t.get("label")), escape(t.get("description"))));
                if (i < tables.size() - 1) sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    @SuppressWarnings("unchecked")
    static class AdminDbTableDataHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String tableName = "patients";
            int page = 1;
            int pageSize = 25;
            String search = "";
            String filter = "";

            if (query != null) {
                for (String param : query.split("&")) {
                    String[] pair = param.split("=");
                    if (pair.length >= 1) {
                        String k = pair[0];
                        String v = pair.length > 1 ? java.net.URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
                        if ("tableName".equalsIgnoreCase(k)) tableName = v;
                        else if ("page".equalsIgnoreCase(k)) try { page = Integer.parseInt(v); } catch(Exception ignored){}
                        else if ("pageSize".equalsIgnoreCase(k)) try { pageSize = Integer.parseInt(v); } catch(Exception ignored){}
                        else if ("search".equalsIgnoreCase(k)) search = v;
                        else if ("filter".equalsIgnoreCase(k)) filter = v;
                    }
                }
            }

            Map<String, Object> data = databaseManagerDAO.getTableData(tableName, page, pageSize, search, filter);
            List<String> cols = (List<String>) data.get("columns");
            List<List<Object>> rows = (List<List<Object>>) data.get("rows");

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":true,");
            sb.append("\"tableName\":\"").append(escape(tableName)).append("\",");
            sb.append("\"page\":").append(data.get("page")).append(",");
            sb.append("\"pageSize\":").append(data.get("pageSize")).append(",");
            sb.append("\"totalRecords\":").append(data.get("totalRecords")).append(",");
            sb.append("\"totalPages\":").append(data.get("totalPages")).append(",");

            sb.append("\"columns\":[");
            for (int i = 0; i < cols.size(); i++) {
                sb.append("\"").append(escape(cols.get(i))).append("\"");
                if (i < cols.size() - 1) sb.append(",");
            }
            sb.append("],\"rows\":[");
            for (int i = 0; i < rows.size(); i++) {
                List<Object> row = rows.get(i);
                sb.append("[");
                for (int j = 0; j < row.size(); j++) {
                    sb.append("\"").append(escape(String.valueOf(row.get(j)))).append("\"");
                    if (j < row.size() - 1) sb.append(",");
                }
                sb.append("]");
                if (i < rows.size() - 1) sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    @SuppressWarnings("unchecked")
    static class AdminDbQueryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String sql = fields.getOrDefault("querySql", "");
            String role = fields.getOrDefault("role", "admin");

            Map<String, Object> result = databaseManagerDAO.executeCustomQuery(sql, role);
            boolean ok = (Boolean) result.getOrDefault("success", false);

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":").append(ok).append(",");
            if (result.containsKey("message")) {
                sb.append("\"message\":\"").append(escape(String.valueOf(result.get("message")))).append("\",");
            }
            if (result.containsKey("status")) {
                sb.append("\"status\":\"").append(escape(String.valueOf(result.get("status")))).append("\",");
            }
            if (result.containsKey("executionTimeMs")) {
                sb.append("\"executionTimeMs\":").append(result.get("executionTimeMs")).append(",");
            }
            if (result.containsKey("rowsReturned")) {
                sb.append("\"rowsReturned\":").append(result.get("rowsReturned")).append(",");
            }
            if (result.containsKey("rowsAffected")) {
                sb.append("\"rowsAffected\":").append(result.get("rowsAffected")).append(",");
            }
            if (result.containsKey("columns")) {
                List<String> cols = (List<String>) result.get("columns");
                sb.append("\"columns\":[");
                for (int i = 0; i < cols.size(); i++) {
                    sb.append("\"").append(escape(cols.get(i))).append("\"");
                    if (i < cols.size() - 1) sb.append(",");
                }
                sb.append("],");
            }
            if (result.containsKey("rows")) {
                List<List<Object>> rows = (List<List<Object>>) result.get("rows");
                sb.append("\"rows\":[");
                for (int i = 0; i < rows.size(); i++) {
                    List<Object> r = rows.get(i);
                    sb.append("[");
                    for (int j = 0; j < r.size(); j++) {
                        sb.append("\"").append(escape(String.valueOf(r.get(j)))).append("\"");
                        if (j < r.size() - 1) sb.append(",");
                    }
                    sb.append("]");
                    if (i < rows.size() - 1) sb.append(",");
                }
                sb.append("]");
            } else {
                if (sb.charAt(sb.length() - 1) == ',') sb.setLength(sb.length() - 1);
            }
            sb.append("}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    static class AdminDbAddRecordHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String tableName = fields.getOrDefault("tableName", "");
            String adminCode = fields.getOrDefault("adminCode", "EMP-000004");

            fields.remove("tableName");
            fields.remove("adminCode");

            boolean ok = databaseManagerDAO.insertRecord(tableName, fields, adminCode);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Record added successfully" : "Failed to add record"));
        }
    }

    static class AdminDbEditRecordHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String tableName = fields.getOrDefault("tableName", "");
            String pkCol = fields.getOrDefault("pkCol", "");
            String pkVal = fields.getOrDefault("pkVal", "");
            String adminCode = fields.getOrDefault("adminCode", "EMP-000004");

            fields.remove("tableName");
            fields.remove("pkCol");
            fields.remove("pkVal");
            fields.remove("adminCode");

            boolean ok = databaseManagerDAO.updateRecord(tableName, pkCol, pkVal, fields, adminCode);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Record Updated Successfully" : "Failed to update record"));
        }
    }

    static class AdminDbDeleteRecordHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String tableName = fields.getOrDefault("tableName", "");
            String pkCol = fields.getOrDefault("pkCol", "");
            String pkVal = fields.getOrDefault("pkVal", "");
            boolean softDelete = "true".equalsIgnoreCase(fields.getOrDefault("softDelete", "true"));
            String adminCode = fields.getOrDefault("adminCode", "EMP-000004");

            boolean ok = databaseManagerDAO.deleteRecord(tableName, pkCol, pkVal, softDelete, adminCode);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Record Deleted Successfully" : "Failed to delete record"));
        }
    }

    static class AdminDbExportHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String tableName = "patients";
            String format = "sql";

            if (query != null) {
                for (String param : query.split("&")) {
                    String[] pair = param.split("=");
                    if (pair.length == 2) {
                        if ("tableName".equalsIgnoreCase(pair[0])) tableName = pair[1];
                        else if ("format".equalsIgnoreCase(pair[0])) format = pair[1];
                    }
                }
            }

            String content;
            String contentType;
            if ("csv".equalsIgnoreCase(format)) {
                content = databaseManagerDAO.exportTableToCSV(tableName);
                contentType = "text/csv";
            } else {
                content = databaseManagerDAO.exportTableToSQL(tableName);
                contentType = "text/plain";
            }

            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=" + tableName + "." + format.toLowerCase());
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
    }

    static class AdminDbBackupHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Map<String, Object> result = databaseManagerDAO.createFullBackup();
            boolean ok = (Boolean) result.getOrDefault("success", false);

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":").append(ok).append(",");
            if (ok) {
                sb.append("\"backupName\":\"").append(escape(String.valueOf(result.get("backupName")))).append("\",");
                sb.append("\"backupDate\":\"").append(escape(String.valueOf(result.get("backupDate")))).append("\",");
                sb.append("\"backupPath\":\"").append(escape(String.valueOf(result.get("backupPath")))).append("\",");
                sb.append("\"fileSize\":\"").append(escape(String.valueOf(result.get("fileSize")))).append("\"");
            } else {
                sb.append("\"message\":\"").append(escape(String.valueOf(result.get("message")))).append("\"");
            }
            sb.append("}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    static class AdminDbRestoreHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);
            String sqlContent = fields.getOrDefault("sqlContent", body);

            Map<String, Object> result = databaseManagerDAO.restoreFullBackup(sqlContent);
            boolean ok = (Boolean) result.getOrDefault("success", false);

            send(exchange, 200, "application/json", String.format(
                "{\"success\":%b,\"message\":\"%s\"}", ok, escape(String.valueOf(result.getOrDefault("message", "Database restoration complete.")))));
        }
    }

    // GET /api/debug/database
    static class DebugDatabaseHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                Map<String, Object> debugInfo = com.hospital.dao.DBConnection.getDebugDatabaseStatus();
                StringBuilder sb = new StringBuilder("{");
                int idx = 0;
                for (Map.Entry<String, Object> entry : debugInfo.entrySet()) {
                    String k = entry.getKey();
                    Object v = entry.getValue();
                    sb.append("\"").append(escape(k)).append("\":");
                    if (v == null) {
                        sb.append("null");
                    } else if (v instanceof Boolean || v instanceof Number) {
                        sb.append(v);
                    } else if (v instanceof Map) {
                        Map<?, ?> map = (Map<?, ?>) v;
                        sb.append("{");
                        int mIdx = 0;
                        for (Map.Entry<?, ?> mEntry : map.entrySet()) {
                            sb.append("\"").append(escape(String.valueOf(mEntry.getKey()))).append("\":");
                            if (mEntry.getValue() instanceof Boolean || mEntry.getValue() instanceof Number) {
                                sb.append(mEntry.getValue());
                            } else {
                                sb.append("\"").append(escape(String.valueOf(mEntry.getValue()))).append("\"");
                            }
                            if (++mIdx < map.size()) sb.append(",");
                        }
                        sb.append("}");
                    } else {
                        sb.append("\"").append(escape(String.valueOf(v))).append("\"");
                    }
                    if (++idx < debugInfo.size()) sb.append(",");
                }
                sb.append("}");
                send(exchange, 200, "application/json", sb.toString());
            } catch (Exception e) {
                com.hospital.dao.DBConnection.logSQLException(e);
                send(exchange, 500, "application/json", String.format("{\"connected\":false,\"originalExceptionMessage\":\"%s\",\"error\":\"%s\"}", escape(e.getMessage()), escape(e.toString())));
            }
        }
    }

    private static Map<String, String> parseQueryParams(java.net.URI uri) {
        Map<String, String> map = new HashMap<>();
        if (uri == null) return map;
        String query = uri.getQuery();
        if (query == null || query.isEmpty()) return map;
        for (String param : query.split("&")) {
            String[] pair = param.split("=", 2);
            if (pair.length == 2) {
                try {
                    map.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8.name()));
                } catch (Exception e) {
                    map.put(pair[0], pair[1]);
                }
            } else if (pair.length == 1) {
                map.put(pair[0], "");
            }
        }
        return map;
    }

    // Nurse Module Handlers
    static class NurseAssignedPatientsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String nurseId = q.getOrDefault("nurseId", q.getOrDefault("nurse_id", "NUR10084"));
            String search = q.getOrDefault("search", "");
            List<NurseAssignment> list = nurseDAO.getAssignedPatients(nurseId, search);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                NurseAssignment a = list.get(i);
                sb.append(String.format("{\"assignmentId\":\"%s\",\"appointmentId\":\"%s\",\"nurseId\":\"%s\",\"nurseName\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorName\":\"%s\",\"ward\":\"%s\",\"roomNumber\":\"%s\",\"bedNumber\":\"%s\",\"admissionDate\":\"%s\",\"status\":\"%s\"}",
                        escape(a.getAssignmentId()), escape(a.getAppointmentId()), escape(a.getNurseId()), escape(a.getNurseName()), escape(a.getPatientId()), escape(a.getPatientName()),
                        escape(a.getDoctorName()), escape(a.getWard()), escape(a.getRoomNumber()), escape(a.getBedNumber()), escape(a.getAdmissionDate()), escape(a.getStatus())));
                if (i < list.size() - 1) sb.append(",");
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    static class NurseVitalsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);

                String pId = f.getOrDefault("patientId", "");
                String temp = f.getOrDefault("temperature", "").trim();
                String bp = f.getOrDefault("bloodPressure", "").trim();
                String spo2 = f.getOrDefault("oxygenSaturation", "").trim();
                String sugar = f.getOrDefault("bloodSugar", "").trim();
                String apptId = f.getOrDefault("appointmentId", f.getOrDefault("token", ""));

                if (pId.isEmpty() || temp.isEmpty() || bp.isEmpty() || spo2.isEmpty() || sugar.isEmpty()) {
                    send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Required vital signs missing (Temperature, Blood Pressure, SpO2, and Blood Sugar are required)\"}");
                    return;
                }

                SessionInfo session = getSession(exchange);
                String sessionNurseId = session != null ? session.userId : "";
                String sessionNurseName = session != null ? session.name : "";

                PatientVital v = new PatientVital(
                        f.get("vitalId"),
                        pId,
                        f.getOrDefault("nurseId", sessionNurseId),
                        f.getOrDefault("nurseName", sessionNurseName),
                        temp,
                        bp,
                        f.getOrDefault("pulseRate", "").trim(),
                        f.getOrDefault("respiratoryRate", "").trim(),
                        spo2,
                        sugar,
                        f.getOrDefault("weight", "").trim(),
                        f.getOrDefault("height", "").trim(),
                        f.get("recordedDate"),
                        f.get("recordedTime")
                );
                v.setAppointmentId(apptId);
                v.setNurseNotes(f.getOrDefault("nurseNotes", ""));
                boolean ok = nurseDAO.recordVitals(v);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Vitals recorded successfully!" : "Failed to record vitals."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String patientId = q.getOrDefault("patientId", q.getOrDefault("patient_id", "")).trim();
                List<PatientVital> list = patientId.isEmpty() ? new ArrayList<>() : nurseDAO.getVitalsForPatient(patientId);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    PatientVital v = list.get(i);
                    sb.append(String.format("{\"vitalId\":\"%s\",\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"nurseName\":\"%s\",\"temperature\":\"%s\",\"bloodPressure\":\"%s\",\"pulseRate\":\"%s\",\"respiratoryRate\":\"%s\",\"oxygenSaturation\":\"%s\",\"bloodSugar\":\"%s\",\"recordedDate\":\"%s\",\"recordedTime\":\"%s\"}",
                            escape(v.getVitalId()), escape(v.getAppointmentId()), escape(v.getPatientId()), escape(v.getNurseName()), escape(v.getTemperature()), escape(v.getBloodPressure()), escape(v.getPulseRate()), escape(v.getRespiratoryRate()), escape(v.getOxygenSaturation()), escape(v.getBloodSugar()), escape(v.getRecordedDate()), escape(v.getRecordedTime())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class DoctorPatientVitalsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String patientId = q.getOrDefault("patientId", q.getOrDefault("patient_id", ""));
            String appointmentId = q.getOrDefault("appointmentId", q.getOrDefault("token", ""));

            PatientVital v = null;
            if (appointmentId != null && !appointmentId.trim().isEmpty()) {
                v = nurseDAO.getVitalsForAppointment(appointmentId.trim());
            }
            if (v == null && patientId != null && !patientId.trim().isEmpty()) {
                List<PatientVital> list = nurseDAO.getVitalsForPatient(patientId.trim());
                if (list != null && !list.isEmpty()) {
                    v = list.get(0);
                }
            }

            if (v != null) {
                String resp = String.format(
                    "{\"hasVitals\":true,\"vitalId\":\"%s\",\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"nurseId\":\"%s\",\"nurseName\":\"%s\",\"bloodPressure\":\"%s\",\"temperature\":\"%s\",\"weight\":\"%s\",\"height\":\"%s\",\"pulseRate\":\"%s\",\"oxygenSaturation\":\"%s\",\"bloodSugar\":\"%s\",\"symptoms\":\"%s\",\"nurseNotes\":\"%s\",\"recordedDate\":\"%s\",\"recordedTime\":\"%s\",\"status\":\"Completed Assessment\"}",
                    escape(v.getVitalId() != null ? v.getVitalId() : ""),
                    escape(v.getAppointmentId() != null ? v.getAppointmentId() : ""),
                    escape(v.getPatientId() != null ? v.getPatientId() : ""),
                    escape(v.getNurseId() != null ? v.getNurseId() : ""),
                    escape(v.getNurseName() != null ? v.getNurseName() : ""),
                    escape(v.getBloodPressure() != null ? v.getBloodPressure() : ""),
                    escape(v.getTemperature() != null ? v.getTemperature() : ""),
                    escape(v.getWeight() != null ? v.getWeight() : ""),
                    escape(v.getHeight() != null ? v.getHeight() : ""),
                    escape(v.getPulseRate() != null ? v.getPulseRate() : ""),
                    escape(v.getOxygenSaturation() != null ? v.getOxygenSaturation() : ""),
                    escape(v.getBloodSugar() != null ? v.getBloodSugar() : ""),
                    escape(v.getSymptoms() != null ? v.getSymptoms() : ""),
                    escape(v.getNurseNotes() != null ? v.getNurseNotes() : ""),
                    escape(v.getRecordedDate() != null ? v.getRecordedDate() : ""),
                    escape(v.getRecordedTime() != null ? v.getRecordedTime() : "")
                );
                send(exchange, 200, "application/json", resp);
                return;
            }
            send(exchange, 200, "application/json", "{\"hasVitals\":false,\"message\":\"Pending Nurse Assessment: No vital checks recorded yet for this patient/appointment.\"}");
        }
    }

    static class NurseNotesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                NursingNote note = new NursingNote(
                        f.get("noteId"),
                        f.getOrDefault("patientId", "PT100842"),
                        f.getOrDefault("nurseId", "NUR10084"),
                        f.getOrDefault("nurseName", "Nurse Priya Sharma"),
                        f.getOrDefault("observation", "Patient resting comfortably. Vitals stable."),
                        f.get("noteDate"),
                        f.get("noteTime")
                );
                boolean ok = nurseDAO.addNursingNote(note);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Nursing note saved successfully!" : "Failed to save nursing note."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String patientId = q.getOrDefault("patientId", q.getOrDefault("patient_id", "PT100842"));
                List<NursingNote> list = nurseDAO.getNursingNotesForPatient(patientId);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    NursingNote n = list.get(i);
                    sb.append(String.format("{\"noteId\":\"%s\",\"patientId\":\"%s\",\"nurseName\":\"%s\",\"observation\":\"%s\",\"noteDate\":\"%s\",\"noteTime\":\"%s\"}",
                            escape(n.getNoteId()), escape(n.getPatientId()), escape(n.getNurseName()), escape(n.getObservation()), escape(n.getNoteDate()), escape(n.getNoteTime())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseMedicationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                String adminId = f.get("adminId");
                String status = f.getOrDefault("status", "Given");
                String time = f.getOrDefault("dosageTime", new SimpleDateFormat("hh:mm a").format(new Date()));
                String reason = f.getOrDefault("missedReason", "");
                String nurseId = f.getOrDefault("nurseId", "NUR10084");
                String nurseName = f.getOrDefault("nurseName", "Nurse Priya Sharma");
                boolean ok = false;
                if (adminId != null && !adminId.isEmpty()) {
                    ok = nurseDAO.updateMedicationStatus(adminId, status, time, reason, nurseId, nurseName);
                } else {
                    MedicationAdmin m = new MedicationAdmin(null, f.getOrDefault("patientId", "PT100842"), f.get("prescriptionId"), f.getOrDefault("medicineName", "Paracetamol 650mg"), f.getOrDefault("dosage", "1 Tablet"), status, time, reason, nurseId, nurseName);
                    ok = nurseDAO.addMedicationAdmin(m);
                }
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Medication administration updated!" : "Failed to update medication administration."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String patientId = q.getOrDefault("patientId", q.getOrDefault("patient_id", "PT100842"));
                List<MedicationAdmin> list = nurseDAO.getMedicationAdmins(patientId);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    MedicationAdmin m = list.get(i);
                    sb.append(String.format("{\"adminId\":\"%s\",\"patientId\":\"%s\",\"medicineName\":\"%s\",\"dosage\":\"%s\",\"status\":\"%s\",\"dosageTime\":\"%s\",\"missedReason\":\"%s\",\"nurseName\":\"%s\"}",
                            escape(m.getAdminId()), escape(m.getPatientId()), escape(m.getMedicineName()), escape(m.getDosage()), escape(m.getStatus()), escape(m.getDosageTime()), escape(m.getMissedReason()), escape(m.getNurseName())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseMonitoringHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                PatientMonitoring mon = new PatientMonitoring(
                        f.get("monitoringId"),
                        f.getOrDefault("patientId", "PT100842"),
                        f.getOrDefault("nurseId", "NUR10084"),
                        f.getOrDefault("nurseName", "Nurse Priya Sharma"),
                        f.getOrDefault("painLevel", "Mild (2/10)"),
                        f.getOrDefault("foodIntake", "Normal Breakfast"),
                        f.getOrDefault("waterIntake", "1.5 Liters"),
                        f.getOrDefault("sleepQuality", "Good (7 Hours)"),
                        f.getOrDefault("urineOutput", "600 ml"),
                        f.getOrDefault("bowelMovement", "Normal"),
                        f.getOrDefault("generalCondition", "Stable & Conscious"),
                        f.getOrDefault("observations", "Patient is responding well to treatment."),
                        f.get("recordedDate"),
                        f.get("recordedTime")
                );
                boolean ok = nurseDAO.recordPatientMonitoring(mon);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Patient monitoring logged!" : "Failed to log monitoring record."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String patientId = q.getOrDefault("patientId", q.getOrDefault("patient_id", "PT100842"));
                List<PatientMonitoring> list = nurseDAO.getPatientMonitoring(patientId);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    PatientMonitoring m = list.get(i);
                    sb.append(String.format("{\"monitoringId\":\"%s\",\"patientId\":\"%s\",\"nurseName\":\"%s\",\"painLevel\":\"%s\",\"foodIntake\":\"%s\",\"waterIntake\":\"%s\",\"sleepQuality\":\"%s\",\"urineOutput\":\"%s\",\"generalCondition\":\"%s\",\"recordedDate\":\"%s\",\"recordedTime\":\"%s\"}",
                            escape(m.getMonitoringId()), escape(m.getPatientId()), escape(m.getNurseName()), escape(m.getPainLevel()), escape(m.getFoodIntake()), escape(m.getWaterIntake()), escape(m.getSleepQuality()), escape(m.getUrineOutput()), escape(m.getGeneralCondition()), escape(m.getRecordedDate()), escape(m.getRecordedTime())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseShiftsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                NurseShift s = new NurseShift(
                        f.get("shiftId"),
                        f.getOrDefault("nurseId", "NUR10084"),
                        f.getOrDefault("nurseName", "Nurse Priya Sharma"),
                        f.getOrDefault("shiftType", "Morning Shift"),
                        f.getOrDefault("startTime", "07:00 AM"),
                        f.getOrDefault("endTime", "03:00 PM"),
                        f.getOrDefault("ward", "ICU Ward 3"),
                        f.getOrDefault("handoverNotes", "All ICU patients monitored. Handed over Bed 4 vitals."),
                        f.getOrDefault("status", "Active")
                );
                boolean ok = nurseDAO.recordShift(s);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Shift details updated!" : "Failed to update shift details."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String nurseId = q.getOrDefault("nurseId", "NUR10084");
                List<NurseShift> list = nurseDAO.getShiftHistory(nurseId);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    NurseShift s = list.get(i);
                    sb.append(String.format("{\"shiftId\":\"%s\",\"nurseName\":\"%s\",\"shiftType\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\",\"ward\":\"%s\",\"handoverNotes\":\"%s\",\"status\":\"%s\"}",
                            escape(s.getShiftId()), escape(s.getNurseName()), escape(s.getShiftType()), escape(s.getStartTime()), escape(s.getEndTime()), escape(s.getWard()), escape(s.getHandoverNotes()), escape(s.getStatus())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseInjectionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                InjectionRecord inj = new InjectionRecord(
                        f.get("injectionId"),
                        f.getOrDefault("patientId", "PT100842"),
                        f.getOrDefault("nurseId", "NUR10084"),
                        f.getOrDefault("nurseName", "Nurse Priya Sharma"),
                        f.getOrDefault("injectionName", "Inj. Ceftriaxone 1g"),
                        f.getOrDefault("dose", "1g IV"),
                        f.getOrDefault("route", "IV Push"),
                        f.get("recordDate"),
                        f.get("recordTime"),
                        f.getOrDefault("remarks", "Administered slowly over 3 mins.")
                );
                boolean ok = nurseDAO.recordInjection(inj);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Injection record added!" : "Failed to add injection record."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String patientId = q.getOrDefault("patientId", "PT100842");
                List<InjectionRecord> list = nurseDAO.getInjectionRecords(patientId);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    InjectionRecord r = list.get(i);
                    sb.append(String.format("{\"injectionId\":\"%s\",\"patientId\":\"%s\",\"injectionName\":\"%s\",\"dose\":\"%s\",\"route\":\"%s\",\"recordDate\":\"%s\",\"recordTime\":\"%s\",\"remarks\":\"%s\"}",
                            escape(r.getInjectionId()), escape(r.getPatientId()), escape(r.getInjectionName()), escape(r.getDose()), escape(r.getRoute()), escape(r.getRecordDate()), escape(r.getRecordTime()), escape(r.getRemarks())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseInventoryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("POST".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                int qty = 1;
                try { qty = Integer.parseInt(f.getOrDefault("quantity", "1")); } catch (Exception ignored) {}
                InventoryRequest req = new InventoryRequest(
                        f.get("requestId"),
                        f.getOrDefault("nurseId", "NUR10084"),
                        f.getOrDefault("nurseName", "Nurse Priya Sharma"),
                        f.getOrDefault("itemName", "Sterile Surgical Gloves (Medium)"),
                        qty,
                        "Pending",
                        new SimpleDateFormat("yyyy-MM-dd").format(new Date()),
                        f.getOrDefault("remarks", "Urgent requirement for ICU Ward 3")
                );
                boolean ok = nurseDAO.createInventoryRequest(req);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Inventory request submitted!" : "Failed to submit inventory request."));
            } else if ("PUT".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                String reqId = f.get("requestId");
                String status = f.getOrDefault("status", "Approved");
                String approvedBy = f.getOrDefault("approvedBy", "Hospital Admin");
                boolean ok = nurseDAO.updateInventoryRequestStatus(reqId, status, approvedBy);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Request status updated!" : "Failed to update status."));
            } else {
                List<InventoryRequest> list = nurseDAO.getAllInventoryRequests();
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    InventoryRequest r = list.get(i);
                    sb.append(String.format("{\"requestId\":\"%s\",\"nurseName\":\"%s\",\"itemName\":\"%s\",\"quantity\":%d,\"status\":\"%s\",\"requestDate\":\"%s\",\"remarks\":\"%s\",\"approvedBy\":\"%s\"}",
                            escape(r.getRequestId()), escape(r.getNurseName()), escape(r.getItemName()), r.getQuantity(), escape(r.getStatus()), escape(r.getRequestDate()), escape(r.getRemarks()), escape(r.getApprovedBy())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseEmergencyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("POST".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                String ptId = f.getOrDefault("patientId", "");
                String ptName = f.getOrDefault("patientName", "");
                if (ptName.isEmpty() && !ptId.isEmpty()) {
                    try {
                        com.hospital.model.Patient p = patientDAO.getPatientById(ptId);
                        if (p != null && p.getName() != null) ptName = p.getName();
                    } catch(Exception ignored){}
                }
                if (ptName.isEmpty()) ptName = "Patient";

                EmergencyAlert alert = new EmergencyAlert(
                        f.get("alertId"),
                        ptId,
                        ptName,
                        f.getOrDefault("roomNumber", "Room-101"),
                        f.getOrDefault("ward", "General Ward"),
                        f.getOrDefault("nurseId", "NUR-STAFF"),
                        f.getOrDefault("nurseName", f.getOrDefault("nurse", "Staff Nurse")),
                        f.getOrDefault("alertType", "Emergency Medical Assistance Required"),
                        new SimpleDateFormat("hh:mm a").format(new Date())
                );
                boolean ok = nurseDAO.createEmergencyAlert(alert);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "🚨 EMERGENCY ALERT BROADCASTED TO DOCTOR & ADMIN DASHBOARDS!" : "Failed to broadcast emergency alert."));
            } else if ("PUT".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                String alertId = f.get("alertId");
                String resolvedBy = f.getOrDefault("resolvedBy", "Attending Physician");
                boolean ok = nurseDAO.resolveEmergencyAlert(alertId, resolvedBy);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Emergency alert marked resolved!" : "Failed to resolve alert."));
            } else {
                List<EmergencyAlert> list = nurseDAO.getActiveEmergencyAlerts();
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < list.size(); i++) {
                    EmergencyAlert a = list.get(i);
                    sb.append(String.format("{\"alertId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"roomNumber\":\"%s\",\"ward\":\"%s\",\"nurseName\":\"%s\",\"alertType\":\"%s\",\"alertTime\":\"%s\",\"status\":\"%s\"}",
                            escape(a.getAlertId()), escape(a.getPatientId()), escape(a.getPatientName()), escape(a.getRoomNumber()), escape(a.getWard()), escape(a.getNurseName()), escape(a.getAlertType()), escape(a.getAlertTime()), escape(a.getStatus())));
                    if (i < list.size() - 1) sb.append(",");
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
            }
        }
    }

    static class NurseProfileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("POST".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                String email = f.get("email");
                String newPassword = f.get("newPassword");
                boolean ok = nurseDAO.changePassword(email, newPassword);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Password updated successfully!" : "Failed to update password."));
            } else if ("PUT".equalsIgnoreCase(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = parseJsonFlat(body);
                Nurse nurse = nurseDAO.getNurseById(f.getOrDefault("nurseId", "NUR10084"));
                if (nurse == null) nurse = new Nurse();
                nurse.setNurseId(f.getOrDefault("nurseId", "NUR10084"));
                nurse.setName(f.getOrDefault("name", "Nurse Priya Sharma"));
                nurse.setGender(f.getOrDefault("gender", "Female"));
                nurse.setPhone(f.getOrDefault("phone", "+91 98765 43217"));
                nurse.setDepartment(f.getOrDefault("department", "ICU & Emergency Ward"));
                nurse.setQualification(f.getOrDefault("qualification", "B.Sc Nursing"));
                nurse.setShift(f.getOrDefault("shift", "Morning"));
                nurse.setAddress(f.getOrDefault("address", "124 Healthcare Enclave, City"));
                boolean ok = nurseDAO.updateNurseProfile(nurse);
                send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Profile updated successfully!" : "Failed to update profile."));
            } else {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                String email = q.getOrDefault("email", "nurse@niramaya.health");
                Nurse n = nurseDAO.getNurseByEmail(email);
                if (n == null) n = nurseDAO.getNurseById("NUR10084");
                if (n == null) {
                    n = new Nurse("NUR10084", "NUR10084", "Nurse Priya Sharma", "Female", "1995-06-15", "+91 98765 43217", "nurse@niramaya.health", "ICU & Emergency Ward", "B.Sc Nursing", 5, "Morning", "2023-04-10", "124 Healthcare Enclave, City", PasswordUtil.hash("demo1234"));
                }
                String json = String.format("{\"nurseId\":\"%s\",\"employeeCode\":\"%s\",\"name\":\"%s\",\"gender\":\"%s\",\"email\":\"%s\",\"phone\":\"%s\",\"department\":\"%s\",\"qualification\":\"%s\",\"experienceYears\":%d,\"shift\":\"%s\",\"joiningDate\":\"%s\",\"address\":\"%s\",\"status\":\"%s\"}",
                        escape(n.getNurseId()), escape(n.getEmployeeCode()), escape(n.getName()), escape(n.getGender()), escape(n.getEmail()), escape(n.getPhone()), escape(n.getDepartment()), escape(n.getQualification()), n.getExperienceYears(), escape(n.getShift()), escape(n.getJoiningDate()), escape(n.getAddress()), escape(n.getStatus()));
                send(exchange, 200, "application/json", json);
            }
        }
    }

    static class NurseDashboardStatsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String nurseId = q.getOrDefault("nurseId", "NUR10084");
            List<NurseAssignment> patients = nurseDAO.getAssignedPatients(nurseId, "");
            List<EmergencyAlert> alerts = nurseDAO.getActiveEmergencyAlerts();
            List<InventoryRequest> invReqs = nurseDAO.getAllInventoryRequests();

            String json = String.format("{\"success\":true,\"assignedPatientsCount\":%d,\"todayPatientsCount\":%d,\"pendingTasksCount\":%d,\"medicinesDueCount\":%d,\"emergencyAlertsCount\":%d,\"currentShift\":\"Morning Shift (07:00 AM - 03:00 PM)\",\"ward\":\"ICU Ward 3\"}",
                    patients.size(), patients.size(), 4, 3, alerts.size());
            send(exchange, 200, "application/json", json);
        }
    }

    // POST /api/daily-report/send
    static class DailyReportSendHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> fields = parseJsonFlat(body);

            String role = fields.getOrDefault("senderRole", fields.getOrDefault("role", "Doctor")).trim();
            String senderId = fields.getOrDefault("senderId", fields.getOrDefault("userId", "DOC10084")).trim();
            String senderName = fields.getOrDefault("senderName", fields.getOrDefault("name", "Medical Officer")).trim();
            String department = fields.getOrDefault("department", "Cardiology").trim();
            String reportDate = fields.getOrDefault("reportDate", fields.getOrDefault("date", new SimpleDateFormat("yyyy-MM-dd").format(new Date()))).trim();
            String summaryNotes = fields.getOrDefault("summaryNotes", fields.getOrDefault("notes", "All daily tasks completed successfully.")).trim();

            int totalPatients = 0;
            try { totalPatients = Integer.parseInt(fields.getOrDefault("totalPatients", "0")); } catch (Exception ignored) {}
            int totalTasksCompleted = 0;
            try { totalTasksCompleted = Integer.parseInt(fields.getOrDefault("totalTasksCompleted", "0")); } catch (Exception ignored) {}
            int totalPending = 0;
            try { totalPending = Integer.parseInt(fields.getOrDefault("totalPending", "0")); } catch (Exception ignored) {}
            double revenueGenerated = 0.0;
            try { revenueGenerated = Double.parseDouble(fields.getOrDefault("revenueGenerated", "0")); } catch (Exception ignored) {}
            String metricsJson = fields.getOrDefault("metricsJson", "{}");

            String reportId = "DLY-" + System.currentTimeMillis();
            String nowStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());

            DailyReport report = new DailyReport(
                    reportId, role, senderId, senderName, department,
                    reportDate, summaryNotes, totalPatients, totalTasksCompleted,
                    totalPending, revenueGenerated, metricsJson, "Submitted", nowStr
            );

            boolean ok = dailyReportDAO.saveReport(report);

            if (ok) {
                String title = "📄 Daily Report: " + role + " (" + senderName + ")";
                String message = String.format("Daily report for %s submitted by %s (%s). Patients: %d, Tasks: %d, Revenue: ₹%.2f. Summary: %s",
                        reportDate, senderName, role, totalPatients, totalTasksCompleted, revenueGenerated, summaryNotes);
                notificationManager.addNotification(title, message, "Daily Report");
            }

            String json = String.format("{\"success\":%b,\"reportId\":\"%s\",\"message\":\"%s\"}",
                    ok, escape(reportId), ok ? "Daily report submitted successfully to Admin!" : "Failed to save daily report.");
            send(exchange, 200, "application/json", json);
        }
    }

    // GET /api/daily-reports
    static class DailyReportsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String date = q.get("date");
            String role = q.get("role");

            List<DailyReport> list;
            if (date != null && !date.trim().isEmpty()) {
                list = dailyReportDAO.getReportsByDate(date.trim());
            } else if (role != null && !role.trim().isEmpty()) {
                list = dailyReportDAO.getReportsByRole(role.trim());
            } else {
                list = dailyReportDAO.getAllReports();
            }

            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                DailyReport r = list.get(i);
                sb.append(String.format(
                        "{\"reportId\":\"%s\",\"senderRole\":\"%s\",\"senderId\":\"%s\",\"senderName\":\"%s\",\"department\":\"%s\",\"reportDate\":\"%s\",\"summaryNotes\":\"%s\",\"totalPatients\":%d,\"totalTasksCompleted\":%d,\"totalPending\":%d,\"revenueGenerated\":%.2f,\"metricsJson\":\"%s\",\"status\":\"%s\",\"createdAt\":\"%s\"}",
                        escape(r.getReportId()), escape(r.getSenderRole()), escape(r.getSenderId()), escape(r.getSenderName()), escape(r.getDepartment()), escape(r.getReportDate()), escape(r.getSummaryNotes()), r.getTotalPatients(), r.getTotalTasksCompleted(), r.getTotalPending(), r.getRevenueGenerated(), escape(r.getMetricsJson()), escape(r.getStatus()), escape(r.getCreatedAt())));
                if (i < list.size() - 1) sb.append(",");
            }
            sb.append("]");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // =========================================================================
    // WORKFLOW HANDLERS FOR TODAY'S WORK & COMPLETED HISTORY
    // =========================================================================

    private static String readRequestBodyStr(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String formatAppointmentsJsonList(List<Appointment> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            Appointment a = list.get(i);
            String pName = a.getPatientName() != null ? a.getPatientName().trim() : "";
            String pAge = "";
            String pGender = "";
            if (a.getPatientId() != null && !a.getPatientId().isEmpty()) {
                try {
                    com.hospital.model.Patient pt = patientDAO.getPatientById(a.getPatientId());
                    if (pt != null) {
                        if (pName.isEmpty() && pt.getName() != null && !pt.getName().isEmpty()) {
                            pName = pt.getName();
                        }
                        if (pt.getAge() > 0) pAge = pt.getAge() + " Yrs";
                        if (pt.getGender() != null && !pt.getGender().trim().isEmpty()) pGender = pt.getGender().trim();
                    }
                } catch(Exception ignored){}
            }
            if (pName.isEmpty()) pName = "Patient";
            String pAgeGender = !pAge.isEmpty() && !pGender.isEmpty() ? (pAge + " / " + pGender)
                    : (!pAge.isEmpty() ? pAge : pGender);

            String dName = a.getDoctorName() != null ? a.getDoctorName().trim() : "";
            if (dName.isEmpty() && a.getDoctorId() != null && !a.getDoctorId().isEmpty()) {
                try {
                    com.hospital.model.Doctor dt = doctorDAO.getDoctorById(a.getDoctorId());
                    if (dt != null && dt.getName() != null && !dt.getName().isEmpty()) {
                        dName = dt.getName();
                    }
                } catch(Exception ignored){}
            }
            if (dName.isEmpty()) dName = "Consulting Doctor";

            String apptType = a.getAppointmentType() != null && !a.getAppointmentType().isEmpty() ? a.getAppointmentType() : "Online Booking";
            sb.append(String.format(
                "{\"appointmentId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"age\":\"%s\",\"gender\":\"%s\",\"ageGender\":\"%s\",\"patientAge\":\"%s\",\"patientGender\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"%s\",\"date\":\"%s\",\"time\":\"%s\",\"status\":\"%s\",\"paymentStatus\":\"%s\",\"appointmentType\":\"%s\"}",
                escape(a.getAppointmentId()), escape(a.getPatientId()), escape(pName),
                escape(pAge), escape(pGender), escape(pAgeGender), escape(pAge), escape(pGender),
                escape(a.getDoctorId()), escape(dName),
                escape(a.getDepartment()), escape(a.getAppointmentDate()), escape(a.getAppointmentTime()),
                escape(a.getStatus()), escape(a.getPaymentStatus()), escape(apptType)
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String formatNurseAssignmentsJsonList(List<NurseAssignment> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            NurseAssignment a = list.get(i);
            sb.append(String.format(
                "{\"assignmentId\":\"%s\",\"appointmentId\":\"%s\",\"nurseId\":\"%s\",\"nurseName\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorName\":\"%s\",\"ward\":\"%s\",\"roomNumber\":\"%s\",\"bedNumber\":\"%s\",\"admissionDate\":\"%s\",\"status\":\"%s\",\"createdAt\":\"%s\"}",
                escape(a.getAssignmentId()), escape(a.getAppointmentId()), escape(a.getNurseId()), escape(a.getNurseName()), escape(a.getPatientId()),
                escape(a.getPatientName()), escape(a.getDoctorName()), escape(a.getWard()), escape(a.getRoomNumber()),
                escape(a.getBedNumber()), escape(a.getAdmissionDate()), escape(a.getStatus()), escape(a.getCreatedAt())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String formatLabBookingsJsonList(List<LabBooking> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            LabBooking b = list.get(i);
            String pName = b.getPatientName() != null ? b.getPatientName().trim() : "";
            String pAge = b.getPatientAge() != null ? b.getPatientAge().trim() : "";
            String pGender = b.getPatientGender() != null ? b.getPatientGender().trim() : "";
            if (b.getPatientId() != null && !b.getPatientId().isEmpty()) {
                try {
                    com.hospital.model.Patient pt = patientDAO.getPatientById(b.getPatientId());
                    if (pt != null) {
                        if (pName.isEmpty() && pt.getName() != null && !pt.getName().isEmpty()) pName = pt.getName();
                        if (pAge.isEmpty() && pt.getAge() > 0) pAge = pt.getAge() + " Yrs";
                        if (pGender.isEmpty() && pt.getGender() != null && !pt.getGender().isEmpty()) pGender = pt.getGender();
                    }
                } catch(Exception ignored){}
            }
            if (pName.isEmpty()) pName = "Patient";
            if (pAge.isEmpty()) pAge = "28 Yrs";
            if (pGender.isEmpty()) pGender = "Male";

            String dName = b.getDoctorName() != null ? b.getDoctorName().trim() : "";
            String dept = b.getDepartment() != null ? b.getDepartment().trim() : "";
            if (b.getDoctorId() != null && !b.getDoctorId().isEmpty()) {
                try {
                    com.hospital.model.Doctor dt = doctorDAO.getDoctorById(b.getDoctorId());
                    if (dt != null) {
                        if (dName.isEmpty() && dt.getName() != null && !dt.getName().isEmpty()) dName = dt.getName();
                        if (dept.isEmpty() && dt.getDepartment() != null && !dt.getDepartment().isEmpty()) dept = dt.getDepartment();
                    }
                } catch(Exception ignored){}
            }
            if (dName.isEmpty() || dName.contains("Attending") || dName.equalsIgnoreCase("null")) {
                try {
                    List<Appointment> appts = appointmentDAO.getAppointmentsByPatient(b.getPatientId());
                    if (appts != null && !appts.isEmpty()) {
                        for (Appointment ap : appts) {
                            if (ap.getDoctorName() != null && !ap.getDoctorName().isEmpty() && !ap.getDoctorName().contains("Attending")) {
                                dName = ap.getDoctorName();
                                if (dept.isEmpty() && ap.getDepartment() != null && !ap.getDepartment().isEmpty()) dept = ap.getDepartment();
                                break;
                            }
                        }
                    }
                } catch(Exception ignored){}
            }
            if (dName.isEmpty()) dName = "Consulting Doctor";
            if (dept.isEmpty()) dept = "General Medicine";

            sb.append(String.format(
                "{\"bookingId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"patientAge\":\"%s\",\"patientGender\":\"%s\",\"patientPhone\":\"%s\",\"isWalkin\":%b,\"amount\":%.2f,\"paymentMethod\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"department\":\"%s\",\"prescriptionId\":\"%s\",\"testName\":\"%s\",\"bookingDate\":\"%s\",\"bookingTime\":\"%s\",\"status\":\"%s\",\"paymentStatus\":\"%s\",\"createdAt\":\"%s\"}",
                escape(b.getBookingId()), escape(b.getPatientId()), escape(pName), escape(pAge), escape(pGender),
                escape(b.getPatientPhone()), b.isWalkin(), b.getAmount(), escape(b.getPaymentMethod()),
                escape(b.getDoctorId()), escape(dName), escape(dept), escape(b.getPrescriptionId()),
                escape(b.getTestName()), escape(b.getBookingDate()), escape(b.getBookingTime()), escape(b.getStatus()),
                escape(b.getPaymentStatus()), escape(b.getCreatedAt())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String formatPharmacyOrdersJsonList(List<PharmacyOrder> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            PharmacyOrder p = list.get(i);
            String pName = "";
            if (p.isWalkin() && !p.getCustomerName().isEmpty()) {
                pName = p.getCustomerName();
            } else if (p.getPatientId() != null) {
                try {
                    com.hospital.model.Patient pt = patientDAO.getPatientById(p.getPatientId());
                    if (pt != null && pt.getName() != null) pName = pt.getName();
                } catch(Exception ignored){}
            }
            if (pName.isEmpty()) pName = "Patient";

            String dName = "";
            if (p.getDoctorId() != null) {
                try {
                    com.hospital.model.Doctor dt = doctorDAO.getDoctorById(p.getDoctorId());
                    if (dt != null && dt.getName() != null) dName = dt.getName();
                } catch(Exception ignored){}
            }
            if (dName.isEmpty()) dName = p.getDoctorId() != null ? p.getDoctorId() : "Attending Physician";

            sb.append(String.format(
                "{\"orderId\":\"%s\",\"pharmacyToken\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"customerName\":\"%s\",\"customerPhone\":\"%s\",\"isWalkin\":%b,\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"prescriptionId\":\"%s\",\"appointmentId\":\"%s\",\"totalAmount\":%.2f,\"paymentStatus\":\"%s\",\"orderStatus\":\"%s\",\"paymentMethod\":\"%s\",\"transactionId\":\"%s\",\"orderDate\":\"%s\"}",
                escape(p.getOrderId()), escape(p.getPharmacyToken()), escape(p.getPatientId()), escape(pName), escape(p.getCustomerName()), escape(p.getCustomerPhone()), p.isWalkin(), escape(p.getDoctorId()), escape(dName),
                escape(p.getPrescriptionId()), escape(p.getAppointmentId()), p.getTotalAmount(), escape(p.getPaymentStatus()),
                escape(p.getOrderStatus()), escape(p.getPaymentMethod()), escape(p.getTransactionId()), escape(p.getOrderDate())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    // GET /api/doctor/todays-patients
    static class DoctorTodaysPatientsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String doc = q.getOrDefault("doctor", q.get("email"));
            List<Appointment> list = appointmentDAO.getTodaysPatientsForDoctor(doc);
            send(exchange, 200, "application/json", formatAppointmentsJsonList(list));
        }
    }

    // GET /api/doctor/completed-consultations
    static class DoctorCompletedConsultationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String doc = q.getOrDefault("doctor", q.get("email"));
            List<Appointment> list = appointmentDAO.getCompletedConsultationsForDoctor(doc);
            send(exchange, 200, "application/json", formatAppointmentsJsonList(list));
        }
    }

    // POST /api/doctor/complete-consultation
    static class DoctorCompleteConsultationHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> map = parseJsonFlat(body);
            String apptId = map.get("appointmentId");
            if (apptId == null || apptId.trim().isEmpty()) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                apptId = q.get("appointmentId");
            }
            if (apptId == null || apptId.trim().isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Missing appointmentId\"}");
                return;
            }
            boolean ok = appointmentDAO.markAppointmentCompleted(apptId);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Consultation completed successfully" : "Failed to update appointment"));
        }
    }

    // GET /api/nurse/todays-patients
    static class NurseTodaysPatientsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String nurseId = q.get("nurseId");
            List<NurseAssignment> list = nurseDAO.getTodaysAssignedPatients(nurseId);
            send(exchange, 200, "application/json", formatNurseAssignmentsJsonList(list));
        }
    }

    // GET /api/nurse/completed-tasks
    static class NurseCompletedTasksHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String nurseId = q.get("nurseId");
            List<NurseAssignment> list = nurseDAO.getCompletedVitalChecks(nurseId);
            send(exchange, 200, "application/json", formatNurseAssignmentsJsonList(list));
        }
    }

    // POST /api/nurse/complete-vitals
    static class NurseCompleteVitalsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> map = parseJsonFlat(body);
            String assignId = map.get("assignmentId");
            String apptId = map.get("appointmentId");
            if (assignId == null && apptId == null) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                assignId = q.get("assignmentId");
                apptId = q.get("appointmentId");
            }
            boolean ok = nurseDAO.completeVitalCheck(assignId, apptId);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Vital check marked complete" : "Failed to mark vitals complete"));
        }
    }

    // GET /api/lab/todays-orders
    static class LabTodaysOrdersHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<LabBooking> list = labBookingDAO.getTodaysLabOrders();
            send(exchange, 200, "application/json", formatLabBookingsJsonList(list));
        }
    }

    // GET /api/lab/completed-reports
    static class LabCompletedReportsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            SessionInfo completedSession = getSession(exchange);
            List<LabBooking> list;
            if (completedSession != null && "patient".equals(normalizeRoleName(completedSession.role))) {
                // Patients can only read their own completed lab reports.
                String ownPatientId = completedSession.userId == null ? "" : completedSession.userId.trim();
                list = ownPatientId.isEmpty() ? new ArrayList<>() : labBookingDAO.getCompletedReportsByPatient(ownPatientId);
            } else {
                list = labBookingDAO.getCompletedReports();
            }
            send(exchange, 200, "application/json", formatLabBookingsJsonList(list));
        }
    }

    // POST /api/lab/complete-test
    static class LabCompleteTestHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> map = parseJsonFlat(body);
            String bookingId = map.get("bookingId");
            if (bookingId == null || bookingId.trim().isEmpty()) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                bookingId = q.get("bookingId");
            }
            boolean ok = labBookingDAO.markTestCompleted(bookingId);
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Lab test marked completed" : "Failed to update lab test"));
        }
    }

    // GET /api/pharmacy/todays-prescriptions
    static class PharmacyTodaysPrescriptionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<PharmacyOrder> list = pharmacyOrderDAO.getTodaysMedicineOrders();
            send(exchange, 200, "application/json", formatPharmacyOrdersJsonList(list));
        }
    }

    // GET /api/pharmacy/completed-orders
    static class PharmacyCompletedOrdersHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<PharmacyOrder> list = pharmacyOrderDAO.getCompletedOrders();
            send(exchange, 200, "application/json", formatPharmacyOrdersJsonList(list));
        }
    }

    // POST /api/pharmacy/complete-order
    static class PharmacyCompleteOrderHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> map = parseJsonFlat(body);
            String orderId = map.get("orderId");
            if (orderId == null || orderId.trim().isEmpty()) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                orderId = q.get("orderId");
            }
            PharmacyOrder before = orderId != null ? pharmacyOrderDAO.getOrderById(orderId) : null;
            boolean ok = pharmacyOrderDAO.markOrderCompleted(orderId);
            if (ok) {
                // Check each dispensed medicine for low / out of stock after stock deduction
                List<PharmacyOrderItem> dispensedItems = orderId != null ? pharmacyOrderDAO.getOrderItems(orderId) : new ArrayList<>();
                for (PharmacyOrderItem it : dispensedItems) {
                    Medicine med = null;
                    if (it.getMedicineId() != null && !it.getMedicineId().isEmpty()) med = medicineDAO.getMedicineById(it.getMedicineId());
                    if (med == null && it.getMedicineName() != null) med = medicineDAO.getMedicineByName(it.getMedicineName());
                    if (med != null) notifyLowStockIfNeeded(med, "Dispensed");
                }
            }
            String msg;
            if (ok) {
                msg = "Pharmacy order marked completed";
            } else if (before != null && before.getTotalAmount() <= 0) {
                msg = "Price not set. Set the medicine price and collect payment before dispensing this order.";
            } else {
                msg = "Failed to update pharmacy order";
            }
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, msg));
        }
    }

    // GET /api/admin/todays-stats
    static class AdminTodaysStatsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<Appointment> todaysAppts = appointmentDAO.getTodaysAppointments();
            List<LabBooking> todaysLabs = labBookingDAO.getTodaysLabOrders();
            List<PharmacyOrder> todaysPharm = pharmacyOrderDAO.getTodaysMedicineOrders();
            double rev = 0.0;
            for (PharmacyOrder p : todaysPharm) { rev += p.getTotalAmount(); }

            String json = String.format(
                "{\"todayPatients\":%d,\"todayAppointments\":%d,\"todayRevenue\":%.2f,\"todayLabTests\":%d,\"todayPharmacyOrders\":%d,\"todayConsultations\":%d,\"todayAmbulanceRequests\":0,\"todayAdmissions\":0,\"todayDischarges\":0}",
                todaysAppts.size(), todaysAppts.size(), rev, todaysLabs.size(), todaysPharm.size(), todaysAppts.size()
            );
            send(exchange, 200, "application/json", json);
        }
    }

    // GET /api/admin/history
    static class AdminHistoryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String tf = q.getOrDefault("timeframe", "all");
            List<Appointment> appts = appointmentDAO.getAppointmentHistory();
            List<LabBooking> labs = labBookingDAO.getCompletedReports();
            List<PharmacyOrder> orders = pharmacyOrderDAO.getCompletedOrders();

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"timeframe\":\"").append(escape(tf)).append("\",");
            sb.append("\"completedAppointments\":").append(formatAppointmentsJsonList(appts)).append(",");
            sb.append("\"completedLabReports\":").append(formatLabBookingsJsonList(labs)).append(",");
            sb.append("\"completedPharmacyOrders\":").append(formatPharmacyOrdersJsonList(orders));
            sb.append("}");

            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/patient/todays-appointments
    static class PatientTodaysAppointmentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            SessionInfo todaySession = getSession(exchange);
            String patientId = ownPatientId(todaySession);
            List<Appointment> list = appointmentDAO.getTodaysAppointmentsForPatient(patientId);
            send(exchange, 200, "application/json", formatAppointmentsJsonList(list));
        }
    }

    // GET /api/patient/completed-appointments
    static class PatientCompletedAppointmentsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            SessionInfo completedSession = getSession(exchange);
            String patientId = ownPatientId(completedSession);
            List<Appointment> list = appointmentDAO.getCompletedAppointmentsForPatient(patientId);
            send(exchange, 200, "application/json", formatAppointmentsJsonList(list));
        }
    }

    // =========================================================================
    // OPTION A: OPERATION THEATER & BIRTH REGISTRY HANDLERS
    // =========================================================================

    private static String formatOperationReportsJsonList(List<OperationReport> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            OperationReport r = list.get(i);
            sb.append(String.format(
                "{\"reportId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"surgeonId\":\"%s\",\"surgeonName\":\"%s\",\"anesthetistName\":\"%s\",\"procedureName\":\"%s\",\"otRoom\":\"%s\",\"operationDate\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\",\"anesthesiaType\":\"%s\",\"status\":\"%s\",\"findingsNotes\":\"%s\",\"createdAt\":\"%s\"}",
                escape(r.getReportId()), escape(r.getPatientId()), escape(r.getPatientName()),
                escape(r.getSurgeonId()), escape(r.getSurgeonName()), escape(r.getAnesthetistName()),
                escape(r.getProcedureName()), escape(r.getOtRoom()), escape(r.getOperationDate()),
                escape(r.getStartTime()), escape(r.getEndTime()), escape(r.getAnesthesiaType()),
                escape(r.getStatus()), escape(r.getFindingsNotes()), escape(r.getCreatedAt())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String formatBirthReportsJsonList(List<BirthReport> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            BirthReport r = list.get(i);
            sb.append(String.format(
                "{\"reportId\":\"%s\",\"certificateNo\":\"%s\",\"motherId\":\"%s\",\"motherName\":\"%s\",\"fatherName\":\"%s\",\"babyGender\":\"%s\",\"birthWeight\":\"%s\",\"birthDate\":\"%s\",\"birthTime\":\"%s\",\"deliveryType\":\"%s\",\"deliveringDoctor\":\"%s\",\"pediatricianName\":\"%s\",\"bloodGroup\":\"%s\",\"complicationsNotes\":\"%s\",\"createdAt\":\"%s\"}",
                escape(r.getReportId()), escape(r.getCertificateNo()), escape(r.getMotherId()),
                escape(r.getMotherName()), escape(r.getFatherName()), escape(r.getBabyGender()),
                escape(r.getBirthWeight()), escape(r.getBirthDate()), escape(r.getBirthTime()),
                escape(r.getDeliveryType()), escape(r.getDeliveringDoctor()), escape(r.getPediatricianName()),
                escape(r.getBloodGroup()), escape(r.getComplicationsNotes()), escape(r.getCreatedAt())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    // GET & POST /api/operation-reports
    static class OperationReportsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                List<OperationReport> list;
                if (q.containsKey("surgeon")) {
                    list = operationReportDAO.getReportsBySurgeon(q.get("surgeon"));
                } else if (q.containsKey("patientId")) {
                    list = operationReportDAO.getReportsByPatient(q.get("patientId"));
                } else {
                    list = operationReportDAO.getAllReports();
                }
                send(exchange, 200, "application/json", formatOperationReportsJsonList(list));
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readRequestBodyStr(exchange);
                Map<String, String> m = parseJsonFlat(body);

                String reportId = "OT-" + (202600 + new Random().nextInt(9000));
                String patientId = m.getOrDefault("patientId", "PT100842").trim();
                String patientName = m.getOrDefault("patientName", "Patient").trim();
                String surgeonId = m.getOrDefault("surgeonId", "DOC10084").trim();
                String surgeonName = m.getOrDefault("surgeonName", "Attending Surgeon").trim();
                String anesthetistName = m.getOrDefault("anesthetistName", "Dr. S. Nair").trim();
                String procedureName = m.getOrDefault("procedureName", "Surgical Procedure").trim();
                String otRoom = m.getOrDefault("otRoom", "OT Suite 1 - General").trim();
                String operationDate = m.getOrDefault("operationDate", new SimpleDateFormat("yyyy-MM-dd").format(new Date())).trim();
                String startTime = m.getOrDefault("startTime", "09:00 AM").trim();
                String endTime = m.getOrDefault("endTime", "11:00 AM").trim();
                String anesthesiaType = m.getOrDefault("anesthesiaType", "General Anesthesia").trim();
                String status = m.getOrDefault("status", "Scheduled").trim();
                String findingsNotes = m.getOrDefault("findingsNotes", "Pre-op evaluation complete.").trim();
                String now = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());

                OperationReport r = new OperationReport(reportId, patientId, patientName, surgeonId, surgeonName,
                        anesthetistName, procedureName, otRoom, operationDate, startTime, endTime, anesthesiaType,
                        status, findingsNotes, now);

                boolean ok = operationReportDAO.createReport(r);
                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"reportId\":\"%s\",\"message\":\"%s\"}",
                        ok, escape(reportId), ok ? "Surgery scheduled successfully (ID: " + reportId + ")" : "Failed to record surgery"));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    // POST /api/operation-reports/update-status
    static class UpdateOperationStatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> m = parseJsonFlat(body);
            String reportId = m.getOrDefault("reportId", "").trim();
            String status = m.getOrDefault("status", "Completed").trim();
            String findingsNotes = m.get("findingsNotes");

            if (reportId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"reportId is required\"}");
                return;
            }

            boolean ok = operationReportDAO.updateStatus(reportId, status, findingsNotes);
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":%b,\"message\":\"%s\"}",
                    ok, ok ? "Operation report status updated to " + escape(status) : "Failed to update operation report"));
        }
    }

    // GET & POST /api/birth-reports
    static class BirthReportsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                if (q.containsKey("certificateNo")) {
                    BirthReport r = birthReportDAO.getBirthReportByCertificate(q.get("certificateNo"));
                    if (r != null) {
                        List<BirthReport> single = Collections.singletonList(r);
                        send(exchange, 200, "application/json", formatBirthReportsJsonList(single));
                    } else {
                        send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Certificate not found\"}");
                    }
                    return;
                }
                List<BirthReport> list = birthReportDAO.getAllBirthReports();
                send(exchange, 200, "application/json", formatBirthReportsJsonList(list));
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readRequestBodyStr(exchange);
                Map<String, String> m = parseJsonFlat(body);

                String reportId = "BR-" + (202600 + new Random().nextInt(9000));
                String certNo = m.getOrDefault("certificateNo", "BC-2026-" + (1000 + new Random().nextInt(9000))).trim();
                String motherId = m.getOrDefault("motherId", "PT" + (100000 + new Random().nextInt(900000))).trim();
                String motherName = m.getOrDefault("motherName", "Mother Name").trim();
                String fatherName = m.getOrDefault("fatherName", "").trim();
                String babyGender = m.getOrDefault("babyGender", "Female").trim();
                String birthWeight = m.getOrDefault("birthWeight", "3.2 kg").trim();
                String birthDate = m.getOrDefault("birthDate", new SimpleDateFormat("yyyy-MM-dd").format(new Date())).trim();
                String birthTime = m.getOrDefault("birthTime", new SimpleDateFormat("hh:mm a").format(new Date())).trim();
                String deliveryType = m.getOrDefault("deliveryType", "Normal Vaginal Delivery").trim();
                String deliveringDoctor = m.getOrDefault("deliveringDoctor", "Dr. Meera Iyer").trim();
                String pediatricianName = m.getOrDefault("pediatricianName", "Dr. Rajesh Kumar").trim();
                String bloodGroup = m.getOrDefault("bloodGroup", "O+").trim();
                String complicationsNotes = m.getOrDefault("complicationsNotes", "Healthy newborn. Vitals stable.").trim();
                String now = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());

                BirthReport r = new BirthReport(reportId, certNo, motherId, motherName, fatherName, babyGender,
                        birthWeight, birthDate, birthTime, deliveryType, deliveringDoctor, pediatricianName,
                        bloodGroup, complicationsNotes, now);

                boolean ok = birthReportDAO.createBirthReport(r);
                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"reportId\":\"%s\",\"certificateNo\":\"%s\",\"message\":\"%s\"}",
                        ok, escape(reportId), escape(certNo), ok ? "Birth certificate issued successfully (" + certNo + ")" : "Failed to record birth"));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    // =========================================================================
    // OPTION B: IPD BED & ADMISSION MANAGEMENT HANDLERS
    // =========================================================================

    // GET & POST /api/leave-requests - staff submit and view their own leave requests
    static class LeaveRequestsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo s = getSession(exchange);
            if (s == null) {
                send(exchange, 401, "application/json", "{\"success\":false,\"authRequired\":true,\"message\":\"Please sign in to continue.\"}");
                return;
            }
            String method = exchange.getRequestMethod();
            String email = s.email == null ? "" : s.email.trim();
            if ("GET".equalsIgnoreCase(method)) {
                StringBuilder sb = new StringBuilder("[");
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement("SELECT * FROM leave_requests WHERE LOWER(email)=LOWER(?) ORDER BY created_at DESC")) {
                    ps.setString(1, email);
                    try (ResultSet rs = ps.executeQuery()) {
                        int count = 0;
                        while (rs.next()) {
                            if (count > 0) sb.append(",");
                            sb.append(leaveRequestJson(rs));
                            count++;
                        }
                    }
                } catch (Exception e) {
                    System.err.println("Leave request load error: " + e.getMessage());
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> m = parseJsonFlat(readRequestBodyStr(exchange));
            String leaveType = m.getOrDefault("leaveType", "").trim();
            String fromDate = m.getOrDefault("fromDate", "").trim();
            String toDate = m.getOrDefault("toDate", "").trim();
            String reason = m.getOrDefault("reason", "").trim();
            if (leaveType.isEmpty() || fromDate.isEmpty() || toDate.isEmpty() || reason.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Please fill the leave type, dates and reason.\"}");
                return;
            }
            if (toDate.compareTo(fromDate) < 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"End date cannot be before the start date.\"}");
                return;
            }
            String leaveId = "LV-" + System.currentTimeMillis();
            String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
            boolean ok = false;
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement("INSERT INTO leave_requests (leave_id, email, role, staff_name, leave_type, from_date, to_date, reason, status, admin_notes, reviewed_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'Pending', '', '', ?, ?)")) {
                ps.setString(1, leaveId);
                ps.setString(2, email);
                ps.setString(3, normalizeRoleName(s.role));
                ps.setString(4, s.name == null ? "" : s.name);
                ps.setString(5, leaveType);
                ps.setString(6, fromDate);
                ps.setString(7, toDate);
                ps.setString(8, reason);
                ps.setString(9, now);
                ps.setString(10, now);
                ok = ps.executeUpdate() > 0;
            } catch (Exception e) {
                System.err.println("Leave request save error: " + e.getMessage());
            }
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"leaveId\":\"%s\",\"message\":\"%s\"}", ok, escape(leaveId), ok ? "Leave request submitted for admin approval." : "Failed to submit leave request."));
        }
    }

    // GET & POST /api/admin/leave-requests - admin approves or rejects staff leave requests
    static class AdminLeaveRequestsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                StringBuilder sb = new StringBuilder("[");
                try (Connection conn = DBConnection.getConnection();
                     PreparedStatement ps = conn.prepareStatement("SELECT * FROM leave_requests ORDER BY created_at DESC");
                     ResultSet rs = ps.executeQuery()) {
                    int count = 0;
                    while (rs.next()) {
                        if (count > 0) sb.append(",");
                        sb.append(leaveRequestJson(rs));
                        count++;
                    }
                } catch (Exception e) {
                    System.err.println("Admin leave request load error: " + e.getMessage());
                }
                sb.append("]");
                send(exchange, 200, "application/json", sb.toString());
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> m = parseJsonFlat(readRequestBodyStr(exchange));
            String leaveId = m.getOrDefault("leaveId", "").trim();
            String status = m.getOrDefault("status", "").trim();
            String adminNotes = m.getOrDefault("adminNotes", "").trim();
            if (leaveId.isEmpty() || !(status.equalsIgnoreCase("Approved") || status.equalsIgnoreCase("Rejected") || status.equalsIgnoreCase("Pending"))) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"Invalid leave request or status.\"}");
                return;
            }
            SessionInfo s = getSession(exchange);
            String reviewedBy = s != null && s.name != null ? s.name : "Admin";
            String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
            boolean ok = false;
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement("UPDATE leave_requests SET status=?, admin_notes=?, reviewed_by=?, updated_at=? WHERE leave_id=?")) {
                ps.setString(1, status);
                ps.setString(2, adminNotes);
                ps.setString(3, reviewedBy);
                ps.setString(4, now);
                ps.setString(5, leaveId);
                ok = ps.executeUpdate() > 0;
            } catch (Exception e) {
                System.err.println("Admin leave request update error: " + e.getMessage());
            }
            send(exchange, 200, "application/json", String.format("{\"success\":%b,\"message\":\"%s\"}", ok, ok ? "Leave request marked " + escape(status) : "Failed to update leave request."));
        }
    }

    private static String leaveRequestJson(ResultSet rs) throws SQLException {
        return String.format(
                "{\"leaveId\":\"%s\",\"email\":\"%s\",\"role\":\"%s\",\"staffName\":\"%s\",\"leaveType\":\"%s\",\"fromDate\":\"%s\",\"toDate\":\"%s\",\"reason\":\"%s\",\"status\":\"%s\",\"adminNotes\":\"%s\",\"reviewedBy\":\"%s\",\"createdAt\":\"%s\",\"updatedAt\":\"%s\"}",
                escape(rs.getString("leave_id")), escape(rs.getString("email")), escape(rs.getString("role")),
                escape(rs.getString("staff_name")), escape(rs.getString("leave_type")),
                escape(rs.getString("from_date")), escape(rs.getString("to_date")),
                escape(rs.getString("reason")), escape(rs.getString("status")),
                escape(rs.getString("admin_notes")), escape(rs.getString("reviewed_by")),
                escape(rs.getString("created_at")), escape(rs.getString("updated_at")));
    }

    private static String formatIpdBedsJsonList(List<IpdBed> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            IpdBed b = list.get(i);
            String pId = b.getCurrentPatientId() != null ? b.getCurrentPatientId() : "";
            sb.append(String.format(
                "{\"bedId\":\"%s\",\"blockName\":\"%s\",\"floorName\":\"%s\",\"wardType\":\"%s\",\"roomNumber\":\"%s\",\"bedNumber\":\"%s\",\"dailyCharge\":%.2f,\"status\":\"%s\",\"currentAdmissionId\":\"%s\",\"currentPatientName\":\"%s\",\"patientId\":\"%s\",\"currentPatientId\":\"%s\"}",
                escape(b.getBedId()), escape(b.getBlockName()), escape(b.getFloorName() != null ? b.getFloorName() : b.getBlockName()), escape(b.getWardType()),
                escape(b.getRoomNumber()), escape(b.getBedNumber()), b.getDailyCharge(),
                escape(b.getStatus()), escape(b.getCurrentAdmissionId() != null ? b.getCurrentAdmissionId() : ""),
                escape(b.getCurrentPatientName() != null ? b.getCurrentPatientName() : ""),
                escape(pId), escape(pId)
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String formatIpdAdmissionsJsonList(List<IpdAdmission> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            IpdAdmission a = list.get(i);
            sb.append(String.format(
                "{\"admissionId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"patientGender\":\"%s\",\"patientAge\":%d,\"patientPhone\":\"%s\",\"bedId\":\"%s\",\"blockName\":\"%s\",\"floorName\":\"%s\",\"wardType\":\"%s\",\"roomNumber\":\"%s\",\"bedNumber\":\"%s\",\"attendingDoctor\":\"%s\",\"admissionDate\":\"%s\",\"expectedDischargeDate\":\"%s\",\"actualDischargeDate\":\"%s\",\"diagnosis\":\"%s\",\"status\":\"%s\",\"advancePaid\":%.2f,\"createdAt\":\"%s\"}",
                escape(a.getAdmissionId()), escape(a.getPatientId()), escape(a.getPatientName()),
                escape(a.getPatientGender()), a.getPatientAge(), escape(a.getPatientPhone()),
                escape(a.getBedId()), escape(a.getBlockName()), escape(a.getFloorName() != null ? a.getFloorName() : a.getBlockName()), escape(a.getWardType()),
                escape(a.getRoomNumber()), escape(a.getBedNumber()), escape(a.getAttendingDoctor()),
                escape(a.getAdmissionDate()), escape(a.getExpectedDischargeDate()),
                escape(a.getActualDischargeDate() != null ? a.getActualDischargeDate() : ""),
                escape(a.getDiagnosis()), escape(a.getStatus()), a.getAdvancePaid(), escape(a.getCreatedAt())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    // GET & POST /api/ipd/beds
    static class IpdBedsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                List<IpdBed> list = ipdDAO.getAllBeds();
                send(exchange, 200, "application/json", formatIpdBedsJsonList(list));
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readRequestBodyStr(exchange);
                Map<String, String> m = parseJsonFlat(body);
                String bedId = m.getOrDefault("bedId", "").trim();
                String status = m.getOrDefault("status", "Available").trim();
                String patientName = m.get("patientName");
                String admissionId = m.get("admissionId");

                if (bedId.isEmpty()) {
                    send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"bedId is required\"}");
                    return;
                }

                boolean ok = ipdDAO.updateBedStatus(bedId, status, admissionId, patientName);
                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"message\":\"Bed %s status updated to %s\"}",
                        ok, escape(bedId), escape(status)));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    // POST /api/ipd/add-floor (admin only)
    static class IpdAddFloorHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> m = parseJsonFlat(readRequestBodyStr(exchange));
            String floorName = m.getOrDefault("floorName", "").trim();
            String blockName = m.getOrDefault("blockName", floorName).trim();
            String wardType = m.getOrDefault("wardType", "General Ward").trim();
            int roomCount = tryParseInt(m.getOrDefault("roomCount", "0"), 0);
            int bedsPerRoom = tryParseInt(m.getOrDefault("bedsPerRoom", "0"), 0);
            double charge = tryParseDouble(m.getOrDefault("dailyCharge", "1500"), 1500);
            if (floorName.isEmpty() || roomCount <= 0 || bedsPerRoom <= 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"floorName, roomCount and bedsPerRoom are required\"}");
                return;
            }
            boolean ok = ipdDAO.addFloor(floorName, blockName, wardType, roomCount, bedsPerRoom, charge, m.getOrDefault("roomPrefix", ""));
            send(exchange, ok ? 200 : 500, "application/json", String.format(
                    "{\"success\":%b,\"message\":\"%s\"}", ok,
                    ok ? escape(floorName + " floor added with " + roomCount + " rooms and " + (roomCount * bedsPerRoom) + " beds") : "Could not add floor"));
        }
    }

    // POST /api/ipd/add-room (admin only)
    static class IpdAddRoomHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> m = parseJsonFlat(readRequestBodyStr(exchange));
            String floorName = m.getOrDefault("floorName", "").trim();
            String blockName = m.getOrDefault("blockName", floorName).trim();
            String wardType = m.getOrDefault("wardType", "General Ward").trim();
            String roomNumber = m.getOrDefault("roomNumber", "").trim();
            int bedCount = tryParseInt(m.getOrDefault("bedCount", "0"), 0);
            double charge = tryParseDouble(m.getOrDefault("dailyCharge", "1500"), 1500);
            if (floorName.isEmpty() || roomNumber.isEmpty() || bedCount <= 0) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"floorName, roomNumber and bedCount are required\"}");
                return;
            }
            boolean ok = ipdDAO.addRoom(floorName, blockName, wardType, roomNumber, bedCount, charge);
            send(exchange, ok ? 200 : 400, "application/json", String.format(
                    "{\"success\":%b,\"message\":\"%s\"}", ok,
                    ok ? escape("Room " + roomNumber + " added with " + bedCount + " beds") : "Room already exists or could not be added"));
        }
    }

    // GET & POST /api/ipd/admissions
    static class IpdAdmissionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                List<IpdAdmission> list;
                if (q.containsKey("doctor")) {
                    list = ipdDAO.getAdmissionsByDoctor(q.get("doctor"));
                } else if ("all".equalsIgnoreCase(q.get("status"))) {
                    list = ipdDAO.getAllAdmissions();
                } else {
                    list = ipdDAO.getActiveAdmissions();
                }
                send(exchange, 200, "application/json", formatIpdAdmissionsJsonList(list));
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readRequestBodyStr(exchange);
                Map<String, String> m = parseJsonFlat(body);

                String admissionId = "IPD-2026-" + (1000 + new Random().nextInt(9000));
                String patientId = m.getOrDefault("patientId", "").trim();
                if (patientId.isEmpty()) patientId = "WALKIN";
                String patientName = m.getOrDefault("patientName", "").trim();
                if (patientName.isEmpty()) {
                    send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"patientName is required for admission\"}");
                    return;
                }
                String patientGender = m.getOrDefault("patientGender", "Other").trim();
                int patientAge = 0;
                try { patientAge = Integer.parseInt(m.getOrDefault("patientAge", "0").trim()); } catch (Exception ignored) {}
                String patientPhone = m.getOrDefault("patientPhone", "").trim();
                String bedId = m.getOrDefault("bedId", "").trim();
                if (bedId.isEmpty()) {
                    send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"bedId is required for admission\"}");
                    return;
                }
                IpdBed selectedBed = ipdDAO.getBedById(bedId);
                if (selectedBed == null) {
                    send(exchange, 404, "application/json", "{\"success\":false,\"message\":\"Selected bed not found\"}");
                    return;
                }
                String blockName = m.getOrDefault("blockName", selectedBed.getBlockName() != null ? selectedBed.getBlockName() : "").trim();
                String floorName = m.getOrDefault("floorName", selectedBed.getFloorName() != null ? selectedBed.getFloorName() : blockName).trim();
                String wardType = m.getOrDefault("wardType", selectedBed.getWardType() != null ? selectedBed.getWardType() : "").trim();
                String roomNumber = m.getOrDefault("roomNumber", selectedBed.getRoomNumber() != null ? selectedBed.getRoomNumber() : "").trim();
                String bedNumber = m.getOrDefault("bedNumber", selectedBed.getBedNumber() != null ? selectedBed.getBedNumber() : "").trim();
                String attendingDoctor = m.getOrDefault("attendingDoctor", "").trim();
                if (attendingDoctor.isEmpty()) attendingDoctor = "Not assigned";
                String admissionDate = m.getOrDefault("admissionDate", new SimpleDateFormat("yyyy-MM-dd").format(new Date())).trim();
                String expectedDischargeDate = m.getOrDefault("expectedDischargeDate", "").trim();
                String diagnosis = m.getOrDefault("diagnosis", "").trim();
                double advancePaid = 0.0;
                try { advancePaid = Double.parseDouble(m.getOrDefault("advancePaid", "0").trim()); } catch (Exception ignored) {}
                String now = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());

                IpdAdmission adm = new IpdAdmission(admissionId, patientId, patientName, patientGender, patientAge,
                        patientPhone, bedId, blockName, wardType, roomNumber, bedNumber, attendingDoctor,
                        admissionDate, expectedDischargeDate, null, diagnosis, "Admitted", advancePaid, now);
                adm.setFloorName(floorName);

                boolean ok = ipdDAO.admitPatient(adm);
                int statusCode = ok ? 200 : 400;
                send(exchange, statusCode, "application/json", String.format(
                        "{\"success\":%b,\"admissionId\":\"%s\",\"bedId\":\"%s\",\"message\":\"%s\"}",
                        ok, escape(admissionId), escape(bedId), ok ? "Patient admitted successfully (Admission ID: " + admissionId + ", Bed: " + bedId + ")" : "Failed to admit patient: Bed is unavailable, occupied, or under maintenance"));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    // POST /api/ipd/discharge
    static class IpdDischargeHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> m = parseJsonFlat(body);
            String admissionId = m.getOrDefault("admissionId", "").trim();
            String dischargeDate = m.getOrDefault("dischargeDate", new SimpleDateFormat("yyyy-MM-dd").format(new Date())).trim();

            if (admissionId.isEmpty()) {
                String pId = m.getOrDefault("patientId", "").trim();
                String bId = m.getOrDefault("bedId", m.getOrDefault("bedNumber", "")).trim();
                if (!pId.isEmpty() || !bId.isEmpty()) {
                    try (Connection conn = DBConnection.getConnection();
                         PreparedStatement ps = conn.prepareStatement(
                                 "SELECT admission_id FROM ipd_admissions WHERE status = 'Admitted' AND (patient_id = ? OR bed_id = ? OR bed_number = ?) ORDER BY created_at DESC LIMIT 1")) {
                        ps.setString(1, pId);
                        ps.setString(2, bId);
                        ps.setString(3, bId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                admissionId = rs.getString("admission_id");
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }

            if (admissionId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"admissionId is required\"}");
                return;
            }

            boolean ok = ipdDAO.dischargePatient(admissionId, dischargeDate);
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":%b,\"message\":\"%s\"}",
                    ok, ok ? "Inpatient " + escape(admissionId) + " successfully discharged. Bed freed." : "Failed to discharge patient"));
        }
    }

    // =========================================================================
    // POST-DISCHARGE FOLLOW-UP HANDLERS
    // =========================================================================

    private static String formatFollowupsJsonList(List<PostDischargeFollowup> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            PostDischargeFollowup f = list.get(i);
            sb.append(String.format(
                "{\"followupId\":\"%s\",\"admissionId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"dischargeDate\":\"%s\",\"followupDate\":\"%s\",\"dischargeInstructions\":\"%s\",\"clinicalNotes\":\"%s\",\"status\":\"%s\",\"outcomeNotes\":\"%s\",\"contactedBy\":\"%s\",\"contactedAt\":\"%s\",\"followupAppointmentId\":\"%s\",\"createdAt\":\"%s\"}",
                escape(f.getFollowupId()), escape(f.getAdmissionId()), escape(f.getPatientId()),
                escape(f.getPatientName()), escape(f.getDoctorId()), escape(f.getDoctorName()),
                escape(f.getDischargeDate()), escape(f.getFollowupDate()), escape(f.getDischargeInstructions()),
                escape(f.getClinicalNotes()), escape(f.getStatus()), escape(f.getOutcomeNotes()),
                escape(f.getContactedBy()), escape(f.getContactedAt()), escape(f.getFollowupAppointmentId()),
                escape(f.getCreatedAt())
            ));
            if (i < list.size() - 1) sb.append(",");
        }
        sb.append("]");
        return sb.toString();
    }

    // GET & POST /api/ipd/followups
    static class IpdFollowupsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                Map<String, String> q = parseQueryParams(exchange.getRequestURI());
                SessionInfo followupSession = getSession(exchange);
                String requestedPatientId = q.getOrDefault("patientId", "");
                if (isPatient(followupSession)) requestedPatientId = ownPatientId(followupSession);
                List<PostDischargeFollowup> list;
                if (!requestedPatientId.isEmpty()) {
                    list = followUpDAO.getFollowUpsByPatient(requestedPatientId);
                } else if (isPatient(followupSession)) {
                    list = new ArrayList<>();
                } else if (q.containsKey("doctorId")) {
                    list = followUpDAO.getFollowUpsByDoctor(q.get("doctorId"));
                } else {
                    list = followUpDAO.getAllFollowUps();
                }
                send(exchange, 200, "application/json", formatFollowupsJsonList(list));
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readRequestBodyStr(exchange);
                Map<String, String> m = parseJsonFlat(body);
                String folId = m.getOrDefault("followupId", "FOL-" + (100000 + new Random().nextInt(900000))).trim();
                String admissionId = m.getOrDefault("admissionId", "").trim();
                String patientId = m.getOrDefault("patientId", "").trim();
                String patientName = m.getOrDefault("patientName", "Patient").trim();
                String doctorId = m.getOrDefault("doctorId", "").trim();
                String doctorName = m.getOrDefault("doctorName", "Attending Physician").trim();
                String dischargeDate = m.getOrDefault("dischargeDate", new SimpleDateFormat("yyyy-MM-dd").format(new Date())).trim();
                String followupDate = m.getOrDefault("followupDate", java.time.LocalDate.now().plusDays(7).toString()).trim();
                String instructions = m.getOrDefault("dischargeInstructions", "Follow prescribed discharge medications and clinical instructions.").trim();
                String clinicalNotes = m.getOrDefault("clinicalNotes", "").trim();
                String status = m.getOrDefault("status", "Pending").trim();
                String now = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());

                PostDischargeFollowup fol = new PostDischargeFollowup(
                        folId, admissionId, patientId, patientName, doctorId, doctorName,
                        dischargeDate, followupDate, instructions, clinicalNotes, status,
                        null, null, null, null, now
                );
                boolean ok = followUpDAO.createFollowUp(fol);
                send(exchange, 200, "application/json", String.format(
                        "{\"success\":%b,\"followupId\":\"%s\",\"message\":\"%s\"}",
                        ok, escape(folId), ok ? "Follow-up record created successfully" : "Failed to create follow-up record"));
            } else {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
            }
        }
    }

    // POST /api/ipd/followups/update
    static class IpdFollowupUpdateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()) && !"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> m = parseJsonFlat(body);
            String followupId = m.getOrDefault("followupId", "").trim();
            String status = m.getOrDefault("status", "Completed").trim();
            String outcomeNotes = m.getOrDefault("outcomeNotes", "").trim();
            String clinicalNotes = m.getOrDefault("clinicalNotes", null);
            String contactedBy = m.getOrDefault("contactedBy", "Clinical Staff").trim();
            String contactedAt = m.getOrDefault("contactedAt", new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date())).trim();

            if (followupId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"followupId is required\"}");
                return;
            }

            boolean ok = followUpDAO.updateFollowUpOutcome(followupId, status, outcomeNotes, clinicalNotes, contactedBy, contactedAt);
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":%b,\"message\":\"%s\"}",
                    ok, ok ? "Follow-up outcome updated successfully" : "Failed to update follow-up record"));
        }
    }

    // POST /api/ipd/followups/schedule-appointment
    static class IpdFollowupScheduleAppointmentHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> m = parseJsonFlat(body);
            String followupId = m.getOrDefault("followupId", "").trim();
            String appointmentId = m.getOrDefault("appointmentId", "").trim();

            if (followupId.isEmpty()) {
                send(exchange, 400, "application/json", "{\"success\":false,\"message\":\"followupId is required\"}");
                return;
            }

            if (appointmentId.isEmpty()) {
                appointmentId = "APT-" + (10000 + new Random().nextInt(90000));
                String date = m.getOrDefault("appointmentDate", new SimpleDateFormat("yyyy-MM-dd").format(new Date())).trim();
                String time = m.getOrDefault("appointmentTime", "10:00 AM").trim();
                String docId = m.getOrDefault("doctorId", "DOC10084").trim();
                PostDischargeFollowup f = followUpDAO.getFollowUpById(followupId);
                String pId = f != null ? f.getPatientId() : "PT100842";
                String pName = f != null ? f.getPatientName() : "Inpatient Followup";
                String docName = f != null ? f.getDoctorName() : "Dr. Ananya Rao";

                Appointment newAppt = new Appointment();
                newAppt.setAppointmentId(appointmentId);
                newAppt.setPatientId(pId);
                newAppt.setPatientName(pName);
                newAppt.setDoctorId(docId);
                newAppt.setDoctorName(docName);
                newAppt.setDepartment("General Medicine");
                newAppt.setAppointmentDate(date);
                newAppt.setAppointmentTime(time);
                newAppt.setStatus("Confirmed");
                appointmentDAO.createAppointment(newAppt);
            }

            boolean ok = followUpDAO.linkFollowUpAppointment(followupId, appointmentId);
            send(exchange, 200, "application/json", String.format(
                    "{\"success\":%b,\"appointmentId\":\"%s\",\"message\":\"%s\"}",
                    ok, escape(appointmentId), ok ? "Follow-up appointment linked successfully" : "Failed to link appointment"));
        }
    }

    // =========================================================================
    // SMART QUEUE PREDICTION HANDLERS
    // =========================================================================

    // GET /api/queue/overview
    static class QueueOverviewHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }

            List<Doctor> docs = doctorDAO.getAllDoctors();
            List<NurseAssignment> nurseTasks = nurseDAO.getTodaysAssignedPatients(null);
            List<LabBooking> labBookings = labBookingDAO.getTodaysLabOrders();
            List<PharmacyOrder> pharmOrders = pharmacyOrderDAO.getTodaysMedicineOrders();

            int waitingDoctorPatients = 0;
            StringBuilder docBreakdown = new StringBuilder("[");
            for (int i = 0; i < docs.size(); i++) {
                Doctor d = docs.get(i);
                List<Appointment> docAppts = appointmentDAO.getTodaysPatientsForDoctor(d.getDoctorId());
                int count = docAppts != null ? docAppts.size() : 0;
                waitingDoctorPatients += count;
                int estWait = count * 15;
                boolean highLoad = count > 5;
                docBreakdown.append(String.format(
                    "{\"doctorId\":\"%s\",\"doctorName\":\"%s\",\"specialization\":\"%s\",\"waitingCount\":%d,\"estimatedWaitMinutes\":%d,\"highLoadWarning\":%b}",
                    escape(d.getDoctorId()), escape(d.getName()), escape(d.getSpecialization()), count, estWait, highLoad
                ));
                if (i < docs.size() - 1) docBreakdown.append(",");
            }
            docBreakdown.append("]");

            int waitingNurse = nurseTasks != null ? nurseTasks.size() : 0;
            int waitingLab = 0;
            if (labBookings != null) {
                for (LabBooking b : labBookings) {
                    if (!"Completed".equalsIgnoreCase(b.getStatus()) && !"Report Ready".equalsIgnoreCase(b.getStatus())) waitingLab++;
                }
            }
            int waitingPharm = 0;
            if (pharmOrders != null) {
                for (PharmacyOrder p : pharmOrders) {
                    if (!"Dispensed".equalsIgnoreCase(p.getOrderStatus()) && !"Cancelled".equalsIgnoreCase(p.getOrderStatus())) waitingPharm++;
                }
            }

            int avgDoctorWait = waitingDoctorPatients > 0 ? (waitingDoctorPatients * 15) / Math.max(1, docs.size()) : 0;
            int avgNurseWait = waitingNurse * 6;
            int avgLabWait = waitingLab * 20;
            int avgPharmWait = waitingPharm * 6;

            String json = String.format(
                "{\"success\":true,\"totalDoctorWaiting\":%d,\"opdWaiting\":%d,\"totalNurseWaiting\":%d,\"nurseWaiting\":%d,\"totalLabWaiting\":%d,\"labWaiting\":%d,\"totalPharmacyWaiting\":%d,\"pharmacyWaiting\":%d,\"avgDoctorWaitMinutes\":%d,\"avgNurseWaitMinutes\":%d,\"avgLabWaitMinutes\":%d,\"avgPharmacyWaitMinutes\":%d,\"doctorQueues\":%s,\"approximateNotice\":\"Estimated waiting times are approximate algorithmic estimates subject to clinical urgency.\"}",
                waitingDoctorPatients, waitingDoctorPatients, waitingNurse, waitingNurse, waitingLab, waitingLab, waitingPharm, waitingPharm, avgDoctorWait, avgNurseWait, avgLabWait, avgPharmWait, docBreakdown.toString()
            );

            send(exchange, 200, "application/json", json);
        }
    }

    // GET /api/queue/doctor
    static class QueueDoctorHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String doc = q.getOrDefault("doctor", q.getOrDefault("doctorId", q.get("email")));
            List<Appointment> list = appointmentDAO.getTodaysPatientsForDoctor(doc);
            if (list == null) list = new ArrayList<>();

            int totalWaiting = list.size();
            boolean highLoad = totalWaiting > 5;
            int estWaitPerPatient = 15;

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":true,");
            sb.append("\"doctor\":\"").append(escape(doc != null ? doc : "All")).append("\",");
            sb.append("\"totalWaiting\":").append(totalWaiting).append(",");
            sb.append("\"highLoadWarning\":").append(highLoad).append(",");
            sb.append("\"estimatedNextPatientMinutes\":").append(totalWaiting > 0 ? 15 : 0).append(",");
            sb.append("\"nextWaitMinutes\":").append(totalWaiting > 0 ? 15 : 0).append(",");
            sb.append("\"approximateNotice\":\"Estimated waiting times are approximate and subject to clinical urgency.\",");
            sb.append("\"queue\":[");

            for (int i = 0; i < list.size(); i++) {
                Appointment a = list.get(i);
                int pos = i + 1;
                int patientsAhead = i;
                int estWait = patientsAhead * estWaitPerPatient;

                boolean hasVitals = false;
                if (a.getAppointmentId() != null && !a.getAppointmentId().isEmpty()) {
                    hasVitals = (nurseDAO.getVitalsForAppointment(a.getAppointmentId()) != null);
                }

                sb.append(String.format(
                    "{\"position\":%d,\"patientsAhead\":%d,\"estimatedWaitMinutes\":%d,\"appointmentId\":\"%s\",\"token\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"appointmentTime\":\"%s\",\"doctorName\":\"%s\",\"status\":\"%s\",\"isReadyForConsultation\":%b,\"nurseCheckStatus\":\"%s\"}",
                    pos, patientsAhead, estWait, escape(a.getAppointmentId()), escape(a.getAppointmentId()),
                    escape(a.getPatientId()), escape(a.getPatientName()),
                    escape(a.getAppointmentTime()), escape(a.getDoctorName()),
                    escape(a.getStatus()), hasVitals, hasVitals ? "Completed" : "Pending Nurse Assessment"
                ));
                if (i < list.size() - 1) sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/queue/nurse
    static class QueueNurseHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            Map<String, String> q = parseQueryParams(exchange.getRequestURI());
            String nurseId = q.get("nurseId");
            List<NurseAssignment> list = nurseDAO.getTodaysAssignedPatients(nurseId);
            if (list == null) list = new ArrayList<>();

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":true,");
            sb.append("\"totalAwaitingAssessment\":").append(list.size()).append(",");
            sb.append("\"totalWaiting\":").append(list.size()).append(",");
            sb.append("\"averageAssessmentMinutes\":6,");
            sb.append("\"approximateNotice\":\"Assessment waiting times are approximate (calculated at ~6 min per patient).\",");
            sb.append("\"queue\":[");

            for (int i = 0; i < list.size(); i++) {
                NurseAssignment a = list.get(i);
                int pos = i + 1;
                int patientsAhead = i;
                int estWait = patientsAhead * 6;

                String token = a.getAppointmentId();
                if (token == null || token.isEmpty()) {
                    token = a.getAssignmentId();
                }

                String pName = a.getPatientName();
                if (pName == null || pName.trim().isEmpty() || "Patient".equalsIgnoreCase(pName) || pName.toLowerCase().startsWith("patient pt")) {
                    pName = a.getPatientId() != null && !a.getPatientId().isEmpty() ? ("Patient " + a.getPatientId()) : "Patient";
                }

                String docName = a.getDoctorName();
                if (docName == null || docName.trim().isEmpty() || docName.contains("Attending") || docName.contains("Consulting Doctor")) {
                    docName = "Dr. Medical Officer";
                }

                sb.append(String.format(
                    "{\"queuePosition\":%d,\"position\":%d,\"appointmentId\":\"%s\",\"token\":\"%s\",\"patientsAhead\":%d,\"estimatedWaitMinutes\":%d,\"assignmentId\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"doctorName\":\"%s\",\"ward\":\"%s\",\"roomNumber\":\"%s\",\"status\":\"%s\"}",
                    pos, pos, escape(token), escape(token), patientsAhead, estWait, escape(a.getAssignmentId()), escape(a.getPatientId()),
                    escape(pName), escape(docName), escape(a.getWard()),
                    escape(a.getRoomNumber()), escape(a.getStatus())
                ));
                if (i < list.size() - 1) sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/queue/lab
    static class QueueLabHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<LabBooking> all = labBookingDAO.getTodaysLabOrders();
            List<LabBooking> active = new ArrayList<>();
            if (all != null) {
                for (LabBooking b : all) {
                    if (!"Completed".equalsIgnoreCase(b.getStatus()) && !"Report Ready".equalsIgnoreCase(b.getStatus())) {
                        active.add(b);
                    }
                }
            }

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":true,");
            sb.append("\"totalPendingTests\":").append(active.size()).append(",");
            sb.append("\"approximateNotice\":\"Diagnostic test turnaround times are approximate and vary by analyzer workflow.\",");
            sb.append("\"queue\":[");

            int cumulativeWait = 0;
            for (int i = 0; i < active.size(); i++) {
                LabBooking b = active.get(i);
                String tName = b.getTestName() != null ? b.getTestName() : "";
                int testMinutes = 20;
                if (tName.toLowerCase().contains("sugar") || tName.toLowerCase().contains("cbc") || tName.toLowerCase().contains("hemogram")) {
                    testMinutes = 15;
                } else if (tName.toLowerCase().contains("lipid") || tName.toLowerCase().contains("liver") || tName.toLowerCase().contains("kidney") || tName.toLowerCase().contains("thyroid")) {
                    testMinutes = 30;
                }

                sb.append(String.format(
                    "{\"position\":%d,\"testsAhead\":%d,\"estimatedWaitMinutes\":%d,\"bookingId\":\"%s\",\"testName\":\"%s\",\"patientId\":\"%s\",\"patientName\":\"%s\",\"status\":\"%s\",\"paymentStatus\":\"%s\",\"bookingTime\":\"%s\"}",
                    i + 1, i, cumulativeWait, escape(b.getBookingId()), escape(b.getTestName()),
                    escape(b.getPatientId()), escape(b.getPatientName()), escape(b.getStatus()),
                    escape(b.getPaymentStatus()), escape(b.getBookingTime())
                ));
                cumulativeWait += testMinutes;
                if (i < active.size() - 1) sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/queue/pharmacy
    static class QueuePharmacyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            List<PharmacyOrder> all = pharmacyOrderDAO.getTodaysMedicineOrders();
            List<PharmacyOrder> active = new ArrayList<>();
            if (all != null) {
                for (PharmacyOrder p : all) {
                    if (!"Dispensed".equalsIgnoreCase(p.getOrderStatus()) && !"Cancelled".equalsIgnoreCase(p.getOrderStatus())) {
                        active.add(p);
                    }
                }
            }

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"success\":true,");
            sb.append("\"totalPendingOrders\":").append(active.size()).append(",");
            sb.append("\"averageDispensingMinutes\":6,");
            sb.append("\"approximateNotice\":\"Pharmacy dispensing estimates are calculated at ~6 min per order.\",");
            sb.append("\"queue\":[");

            for (int i = 0; i < active.size(); i++) {
                PharmacyOrder p = active.get(i);
                int pos = i + 1;
                int ordersAhead = i;
                int estWait = ordersAhead * 6;

                sb.append(String.format(
                    "{\"position\":%d,\"ordersAhead\":%d,\"estimatedWaitMinutes\":%d,\"orderId\":\"%s\",\"patientId\":\"%s\",\"totalAmount\":%.2f,\"paymentStatus\":\"%s\",\"orderStatus\":\"%s\",\"orderedTime\":\"%s\"}",
                    pos, ordersAhead, estWait, escape(p.getOrderId()), escape(p.getPatientId()),
                    p.getTotalAmount(), escape(p.getPaymentStatus()), escape(p.getOrderStatus()),
                    escape(p.getOrderDate())
                ));
                if (i < active.size() - 1) sb.append(",");
            }
            sb.append("]}");
            send(exchange, 200, "application/json", sb.toString());
        }
    }

    // GET /api/queue/patient
    static class QueuePatientHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            SessionInfo queuePatientSession = getSession(exchange);
            String patientId = ownPatientId(queuePatientSession);

            // 1. Doctor Appointment Queue
            List<Appointment> appts = appointmentDAO.getTodaysAppointmentsForPatient(patientId);
            Appointment activeAppt = null;
            if (appts != null) {
                for (Appointment a : appts) {
                    if (!"COMPLETED".equalsIgnoreCase(a.getStatus()) && !"CANCELLED".equalsIgnoreCase(a.getStatus())) {
                        activeAppt = a;
                        break;
                    }
                }
            }

            int docQueuePos = -1;
            int docPatientsAhead = -1;
            int docEstimatedWait = -1;
            boolean isReady = false;
            String docName = "";
            String token = "";
            String apptStatus = "No active appointment";

            if (activeAppt != null) {
                docName = activeAppt.getDoctorName() != null ? activeAppt.getDoctorName() : "Doctor";
                token = activeAppt.getAppointmentId() != null ? activeAppt.getAppointmentId() : "";
                apptStatus = activeAppt.getStatus();
                List<Appointment> docQueue = appointmentDAO.getTodaysPatientsForDoctor(activeAppt.getDoctorId());
                if (docQueue != null) {
                    for (int i = 0; i < docQueue.size(); i++) {
                        if (docQueue.get(i).getAppointmentId().equalsIgnoreCase(activeAppt.getAppointmentId())) {
                            docQueuePos = i + 1;
                            docPatientsAhead = i;
                            docEstimatedWait = docPatientsAhead * 15;
                            break;
                        }
                    }
                }
                if (docQueuePos == -1) {
                    docQueuePos = 1;
                    docPatientsAhead = 0;
                    docEstimatedWait = 0;
                }
                boolean hasVitals = (nurseDAO.getVitalsForAppointment(activeAppt.getAppointmentId()) != null);
                isReady = hasVitals;
            }

            // 2. Nurse Assessment Queue
            List<NurseAssignment> nurseTasks = nurseDAO.getTodaysAssignedPatients(null);
            int nursePos = -1;
            int nurseWait = -1;
            if (nurseTasks != null) {
                for (int i = 0; i < nurseTasks.size(); i++) {
                    if (patientId.equalsIgnoreCase(nurseTasks.get(i).getPatientId())) {
                        nursePos = i + 1;
                        nurseWait = i * 6;
                        break;
                    }
                }
            }

            // 3. Lab Queue
            List<LabBooking> labList = labBookingDAO.getTodaysLabOrders();
            int labPos = -1;
            int labWait = -1;
            String labTestName = "";
            String labStatus = "";
            int labPendingCount = 0;
            if (labList != null) {
                for (LabBooking b : labList) {
                    if (!"Completed".equalsIgnoreCase(b.getStatus()) && !"Report Ready".equalsIgnoreCase(b.getStatus())) {
                        labPendingCount++;
                        if (labPos == -1 && patientId.equalsIgnoreCase(b.getPatientId())) {
                            labPos = labPendingCount;
                            labWait = (labPendingCount - 1) * 20;
                            labTestName = b.getTestName() != null ? b.getTestName() : "Diagnostic Panel";
                            labStatus = b.getStatus();
                        }
                    }
                }
            }

            // 4. Pharmacy Queue
            List<PharmacyOrder> pharmList = pharmacyOrderDAO.getTodaysMedicineOrders();
            int pharmPos = -1;
            int pharmWait = -1;
            String pharmOrderId = "";
            String pharmStatus = "";
            int pharmPendingCount = 0;
            if (pharmList != null) {
                for (PharmacyOrder p : pharmList) {
                    if (!"Dispensed".equalsIgnoreCase(p.getOrderStatus()) && !"Cancelled".equalsIgnoreCase(p.getOrderStatus())) {
                        pharmPendingCount++;
                        if (pharmPos == -1 && patientId.equalsIgnoreCase(p.getPatientId())) {
                            pharmPos = pharmPendingCount;
                            pharmWait = (pharmPendingCount - 1) * 6;
                            pharmOrderId = p.getOrderId();
                            pharmStatus = p.getOrderStatus();
                        }
                    }
                }
            }

            StringBuilder queuesArr = new StringBuilder("[");
            boolean firstQ = true;
            if (docQueuePos != -1) {
                queuesArr.append(String.format("{\"department\":\"Doctor OPD\",\"doctorName\":\"%s\",\"token\":\"%s\",\"position\":%d,\"estimatedWaitMinutes\":%d,\"status\":\"%s\"}", escape(docName), escape(token), docQueuePos, docEstimatedWait, escape(apptStatus)));
                firstQ = false;
            }
            if (nursePos != -1) {
                if (!firstQ) queuesArr.append(",");
                queuesArr.append(String.format("{\"department\":\"Nurse Assessment\",\"position\":%d,\"estimatedWaitMinutes\":%d,\"status\":\"Assigned\"}", nursePos, nurseWait));
                firstQ = false;
            }
            if (labPos != -1) {
                if (!firstQ) queuesArr.append(",");
                queuesArr.append(String.format("{\"department\":\"Laboratory\",\"testName\":\"%s\",\"position\":%d,\"estimatedWaitMinutes\":%d,\"status\":\"%s\"}", escape(labTestName), labPos, labWait, escape(labStatus)));
                firstQ = false;
            }
            if (pharmPos != -1) {
                if (!firstQ) queuesArr.append(",");
                queuesArr.append(String.format("{\"department\":\"Pharmacy\",\"orderId\":\"%s\",\"position\":%d,\"estimatedWaitMinutes\":%d,\"status\":\"%s\"}", escape(pharmOrderId), pharmPos, pharmWait, escape(pharmStatus)));
                firstQ = false;
            }
            queuesArr.append("]");

            String json = String.format(
                "{\"success\":true,\"patientId\":\"%s\",\"hasActiveAppointment\":%b,\"queues\":%s,\"doctorQueue\":{\"hasQueue\":%b,\"doctorName\":\"%s\",\"token\":\"%s\",\"queuePosition\":%d,\"patientsAhead\":%d,\"estimatedWaitMinutes\":%d,\"appointmentStatus\":\"%s\",\"isReadyForConsultation\":%b},\"nurseQueue\":{\"hasQueue\":%b,\"queuePosition\":%d,\"estimatedWaitMinutes\":%d},\"labQueue\":{\"hasQueue\":%b,\"testName\":\"%s\",\"queuePosition\":%d,\"estimatedWaitMinutes\":%d,\"status\":\"%s\"},\"pharmacyQueue\":{\"hasQueue\":%b,\"orderId\":\"%s\",\"queuePosition\":%d,\"estimatedWaitMinutes\":%d,\"status\":\"%s\"},\"disclaimer\":\"Waiting times are approximate algorithmic estimates subject to clinical urgency. Emergency cases receive immediate priority.\"}",
                escape(patientId), (activeAppt != null), queuesArr.toString(),
                (docQueuePos != -1), escape(docName), escape(token), docQueuePos, docPatientsAhead, docEstimatedWait, escape(apptStatus), isReady,
                (nursePos != -1), nursePos, nurseWait,
                (labPos != -1), escape(labTestName), labPos, labWait, escape(labStatus),
                (pharmPos != -1), escape(pharmOrderId), pharmPos, pharmWait, escape(pharmStatus)
            );
            send(exchange, 200, "application/json", json);
        }
    }

    // =========================================================================
    // BILINGUAL TAMIL AND ENGLISH PATIENT ASSISTANT HANDLER
    // =========================================================================


    private static class DoctorDirectoryCache {
        private static volatile List<Doctor> cachedDoctors = null;
        private static volatile long lastCacheTime = 0;
        private static final long TTL_MS = 20000; // 20 seconds TTL

        public static List<Doctor> getDoctors() {
            long now = System.currentTimeMillis();
            if (cachedDoctors != null && (now - lastCacheTime < TTL_MS)) {
                return cachedDoctors;
            }
            synchronized (DoctorDirectoryCache.class) {
                if (cachedDoctors == null || (now - lastCacheTime >= TTL_MS)) {
                    cachedDoctors = doctorDAO.getAllDoctors();
                    lastCacheTime = now;
                }
            }
            return cachedDoctors;
        }

        public static void invalidate() {
            cachedDoctors = null;
            lastCacheTime = 0;
        }
    }

    static class PatientAssistantHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "application/json", "{\"success\":false,\"message\":\"Method not allowed\"}");
                return;
            }
            String body = readRequestBodyStr(exchange);
            Map<String, String> map = parseJsonFlat(body);
            String rawQuery = map.getOrDefault("query", map.getOrDefault("message", "")).trim();
            String lang = map.getOrDefault("language", "en").trim().toLowerCase();
            boolean isTa = "ta".equalsIgnoreCase(lang) || "tamil".equalsIgnoreCase(lang);
            SessionInfo assistantSession = getSession(exchange);
            String patientId = ownPatientId(assistantSession);

            if (rawQuery.isEmpty()) {
                String errMsg = isTa ? "தயவுசெய்து ஒரு கேள்வியை உள்ளிடவும்." : "Please enter a question or query.";
                send(exchange, 400, "application/json", String.format("{\"success\":false,\"message\":\"%s\"}", escape(errMsg)));
                return;
            }

            String qLower = rawQuery.toLowerCase();

            // 1. Healthcare Safety & Emergency Triage
            boolean isEmergency = qLower.contains("chest pain") || qLower.contains("heart attack") ||
                    qLower.contains("breath") || qLower.contains("unconscious") || qLower.contains("severe bleed") ||
                    qLower.contains("stroke") || qLower.contains("poison") || qLower.contains("suicide") ||
                    qLower.contains("seizure") || qLower.contains("நெஞ்சு வலி") || qLower.contains("மாரடைப்பு") ||
                    qLower.contains("மூச்சு") || qLower.contains("மயக்கம்") || qLower.contains("இரத்தப்போக்கு") ||
                    qLower.contains("ரத்தப்போக்கு") || qLower.contains("வலிப்பு") || qLower.contains("விஷம்");

            if (isEmergency) {
                String title = isTa ? "🚨 அவசர மருத்துவ எச்சரிக்கை (Emergency Alert)" : "🚨 IMMEDIATE MEDICAL EMERGENCY ALERT";
                String text = isTa ?
                        "உங்கள் அறிகுறிகள் உடனடியாக கவனிக்கப்பட வேண்டிய அவசர மருத்துவ நிலையை குறிக்கின்றன.\\n" +
                        "• தயவுசெய்து உடனடியாக 108 என்ற அவசர எண்ணை அழைக்கவும்.\\n" +
                        "• அல்லது நிராமயா மருத்துவமனையின் 24x7 அவசர சிகிச்சைப் பிரிவுக்கு (பிளாக் சி, தரைத்தளம்) உடனடியாக வரவும்.\\n" +
                        "• மருத்துவமனை அவசர உதவி எண்: +91 98765 43210.\\n" +
                        "கவனிக்க: நோயாளி உதவியாளர் ஒரு மருத்துவ நிபுணரின் நேரடி சிகிச்சைக்கு மாற்றாகாது." :
                        "Your reported symptoms indicate a potential medical emergency requiring immediate clinical intervention.\\n" +
                        "• Call 108 Emergency Medical Services immediately.\\n" +
                        "• Or proceed immediately to Niramaya 24x7 Emergency & Trauma Center (Block C, Ground Floor).\\n" +
                        "• Emergency Helpline: +91 98765 43210.\\n" +
                        "Notice: This assistant provides administrative guidance and does not replace emergency medical diagnosis or treatment.";

                send(exchange, 200, "application/json", String.format(
                        "{\"success\":true,\"isEmergency\":true,\"category\":\"EMERGENCY\",\"title\":\"%s\",\"response\":\"%s\",\"reply\":\"%s\",\"language\":\"%s\"}",
                        escape(title), escape(text), escape(text), escape(lang)));
                return;
            }

            // 2. Authenticated Real Data Retrieval
            String category = "GENERAL";
            String title;
            StringBuilder resp = new StringBuilder();

            if (qLower.contains("queue") || qLower.contains("wait") || qLower.contains("position") ||
                qLower.contains("வரிசை") || qLower.contains("காத்திருப்பு") || qLower.contains("நேரம்")) {
                category = "QUEUE";
                title = isTa ? "நேரலை வரிசை நிலை (Live Queue Status)" : "Live Queue & Waiting Time Status";
                List<Appointment> appts = appointmentDAO.getTodaysAppointmentsForPatient(patientId);
                Appointment active = null;
                if (appts != null) {
                    for (Appointment a : appts) {
                        if (!"COMPLETED".equalsIgnoreCase(a.getStatus()) && !"CANCELLED".equalsIgnoreCase(a.getStatus())) {
                            active = a;
                            break;
                        }
                    }
                }
                if (active != null) {
                    List<Appointment> docQueue = appointmentDAO.getTodaysPatientsForDoctor(active.getDoctorId());
                    int pos = 1;
                    if (docQueue != null) {
                        for (int i = 0; i < docQueue.size(); i++) {
                            if (docQueue.get(i).getAppointmentId().equalsIgnoreCase(active.getAppointmentId())) {
                                pos = i + 1;
                                break;
                            }
                        }
                    }
                    int waitMins = Math.max(0, (pos - 1) * 15);
                    if (isTa) {
                        resp.append(String.format("தங்களுக்கு %s மருத்துவரிடம் இன்று முன்பதிவு உள்ளது.\\n", active.getDoctorName()));
                        resp.append(String.format("• டோக்கன் எண்: %s\\n", active.getAppointmentId()));
                        resp.append(String.format("• தற்போதைய வரிசை எண்: #%d\\n", pos));
                        resp.append(String.format("• முன்பாக உள்ள நோயாளிகள்: %d\\n", pos - 1));
                        resp.append(String.format("• உத்தேச காத்திருப்பு நேரம்: ~%d நிமிடங்கள் (தோராயமானது — அவசர சிகிச்சைக்கு முன்னுரிமை அளிக்கப்படும்)\\n", waitMins));
                        resp.append(String.format("• நிலை: %s", active.getStatus()));
                    } else {
                        resp.append(String.format("You have an active appointment today with %s.\\n", active.getDoctorName()));
                        resp.append(String.format("• Token: %s\\n", active.getAppointmentId()));
                        resp.append(String.format("• Queue Position: #%d\\n", pos));
                        resp.append(String.format("• Patients Ahead: %d\\n", pos - 1));
                        resp.append(String.format("• Estimated Wait Time: ~%d minutes (Approximate — subject to clinical urgency)\\n", waitMins));
                        resp.append(String.format("• Status: %s", active.getStatus()));
                    }
                } else {
                    resp.append(isTa ?
                            "இன்றைய வரிசையில் உங்களுக்கான முன்பதிவு எதுவும் இல்லை. தேவைப்பட்டால் 'முன்பதிவு செய்' பிரிவில் பதிவு செய்யலாம்." :
                            "You have no active appointments waiting in today's queue. You can schedule a new consultation via the 'Book Appointment' section.");
                }
            } else if (qLower.contains("doctor") || qLower.contains("specialist") || qLower.contains("cardiolog") ||
                       qLower.contains("pediatric") || qLower.contains("ortho") || qLower.contains("neuro") ||
                       qLower.contains("மருத்துவர்") || qLower.contains("டாக்டர்") || qLower.contains("இருப்பு")) {
                category = "DOCTORS";
                title = isTa ? "மருத்துவர்கள் கிடைக்கும் விவரம் (Doctor Availability)" : "Doctor Availability & Specialists";
                List<Doctor> docs = doctorDAO.getAllDoctors();
                if (docs != null && !docs.isEmpty()) {
                    if (isTa) {
                        resp.append("நிராமயா மருத்துவமனையில் தற்போது கிடைக்கும் மருத்துவர்கள்:\\n");
                        int shown = 0;
                        for (Doctor d : docs) {
                            if (shown++ >= 4) break;
                            String dName = d.getName() != null ? d.getName() : "Doctor";
                            if (!dName.startsWith("Dr.") && !dName.startsWith("Dr ")) dName = "Dr. " + dName;
                            resp.append(String.format("• %s (%s) — அறை: %s | கட்டணம்: ₹%.0f | நிலை: %s\\n",
                                    dName, d.getSpecialization(), "OPD-101",
                                    d.getConsultationFee(), d.getAvailableStatus()));
                        }
                    } else {
                        resp.append("Available doctors at Niramaya Hospital:\\n");
                        int shown = 0;
                        for (Doctor d : docs) {
                            if (shown++ >= 4) break;
                            String dName = d.getName() != null ? d.getName() : "Doctor";
                            if (!dName.startsWith("Dr.") && !dName.startsWith("Dr ")) dName = "Dr. " + dName;
                            resp.append(String.format("• %s (%s) — Room: %s | Fee: ₹%.0f | Status: %s\\n",
                                    dName, d.getSpecialization(), "OPD-101",
                                    d.getConsultationFee(), d.getAvailableStatus()));
                        }
                    }
                } else {
                    resp.append(isTa ? "மருத்துவர்கள் தகவல் தற்போது புதுப்பிக்கப்படுகிறது." : "Doctor directory is currently updating.");
                }
            } else if (qLower.contains("lab") || qLower.contains("test") || qLower.contains("blood") || qLower.contains("report") ||
                       qLower.contains("ஆய்வகம்") || qLower.contains("பரிசோதனை") || qLower.contains("முடிவு") || qLower.contains("அறிக்கை")) {
                category = "LAB";
                title = isTa ? "ஆய்வக பரிசோதனை விவரங்கள் (Laboratory Reports)" : "Laboratory Test Bookings & Reports";
                List<LabBooking> labs = labBookingDAO.getBookingsByPatient(patientId);
                if (labs != null && !labs.isEmpty()) {
                    if (isTa) {
                        resp.append("தங்களின் சமீபத்திய ஆய்வக சோதனைகள்:\\n");
                        int count = 0;
                        for (LabBooking b : labs) {
                            if (count++ >= 3) break;
                            resp.append(String.format("• %s (முன்பதிவு: %s) — நிலை: %s | கட்டணம்: %s\\n",
                                    b.getTestName(), b.getBookingId(), b.getStatus(), b.getPaymentStatus()));
                        }
                    } else {
                        resp.append("Your recent laboratory bookings:\\n");
                        int count = 0;
                        for (LabBooking b : labs) {
                            if (count++ >= 3) break;
                            resp.append(String.format("• %s (Booking: %s) — Status: %s | Payment: %s\\n",
                                    b.getTestName(), b.getBookingId(), b.getStatus(), b.getPaymentStatus()));
                        }
                    }
                } else {
                    resp.append(isTa ?
                            "தங்களிடம் தற்போது நிலுவையில் உள்ள ஆய்வக சோதனைகள் எதுவும் இல்லை. 'ஆய்வகம்' பிரிவில் புதிய சோதனையை பதிவு செய்யலாம்." :
                            "No recent lab test records found for your patient ID. You can book diagnostic tests in the Laboratory section.");
                }
            } else if (qLower.contains("pharmacy") || qLower.contains("medicine") || qLower.contains("prescription") ||
                       qLower.contains("order") || qLower.contains("drug") || qLower.contains("மருந்தகம்") ||
                       qLower.contains("மருந்து") || qLower.contains("மாத்திரை") || qLower.contains("விநியோகம்")) {
                category = "PHARMACY";
                title = isTa ? "மருந்தக ஆர்டர் விவரம் (Pharmacy & Medicines)" : "Pharmacy Orders & Dispensing Status";
                List<PharmacyOrder> orders = pharmacyOrderDAO.getOrdersByPatient(patientId);
                if (orders != null && !orders.isEmpty()) {
                    PharmacyOrder latest = orders.get(0);
                    if (isTa) {
                        resp.append(String.format("தங்களின் சமீபத்திய மருந்தக ஆர்டர் (#%s):\\n", latest.getOrderId()));
                        resp.append(String.format("• நிலை: %s\\n", latest.getOrderStatus()));
                        resp.append(String.format("• தொகை: ₹%.2f (%s)\\n", latest.getTotalAmount(), latest.getPaymentStatus()));
                        resp.append(String.format("• தேதி: %s\\n", latest.getOrderDate()));
                    } else {
                        resp.append(String.format("Your latest pharmacy order (#%s):\\n", latest.getOrderId()));
                        resp.append(String.format("• Status: %s\\n", latest.getOrderStatus()));
                        resp.append(String.format("• Amount: ₹%.2f (%s)\\n", latest.getTotalAmount(), latest.getPaymentStatus()));
                        resp.append(String.format("• Ordered: %s\\n", latest.getOrderDate()));
                    }
                } else {
                    resp.append(isTa ?
                            "தங்களிடம் பதிவு செய்யப்பட்ட மருந்தக ஆர்டர்கள் எதுவும் இல்லை." :
                            "No pharmacy orders found linked to your patient profile.");
                }
            } else if (qLower.contains("bed") || qLower.contains("ipd") || qLower.contains("admit") ||
                       qLower.contains("admission") || qLower.contains("discharge") || qLower.contains("ward") ||
                       qLower.contains("படுக்கை") || qLower.contains("அனுமதி") || qLower.contains("வார்டு")) {
                category = "IPD";
                title = isTa ? "உள்நோயாளி & படுக்கை விவரம் (Inpatient & Bed Allocation)" : "Inpatient Department (IPD) & Bed Status";
                List<IpdAdmission> adms = ipdDAO.getAdmissionsByPatient(patientId);
                IpdAdmission active = null;
                if (adms != null) {
                    for (IpdAdmission a : adms) {
                        if ("Admitted".equalsIgnoreCase(a.getStatus())) { active = a; break; }
                    }
                }
                if (active != null) {
                    if (isTa) {
                        resp.append("தங்களுக்கு உள்நோயாளி அனுமதி (IPD) உள்ளது:\\n");
                        resp.append(String.format("• அனுமதி எண்: %s\\n", active.getAdmissionId()));
                        resp.append(String.format("• படுக்கை: %s (%s, அறை: %s)\\n", active.getBedNumber(), active.getBlockName(), active.getRoomNumber()));
                        resp.append(String.format("• மருத்துவர்: %s\\n", active.getAttendingDoctor()));
                        resp.append(String.format("• அனுமதி தேதி: %s\\n", active.getAdmissionDate()));
                    } else {
                        resp.append("You have an active Inpatient (IPD) admission:\\n");
                        resp.append(String.format("• Admission ID: %s\\n", active.getAdmissionId()));
                        resp.append(String.format("• Bed: %s (%s, Room: %s)\\n", active.getBedNumber(), active.getBlockName(), active.getRoomNumber()));
                        resp.append(String.format("• Attending Doctor: %s\\n", active.getAttendingDoctor()));
                        resp.append(String.format("• Admitted On: %s\\n", active.getAdmissionDate()));
                    }
                } else {
                    resp.append(isTa ?
                            "தற்போது தாங்கள் உள்நோயாளியாக அனுமதிக்கப்படவில்லை. தேவையானால் வரவேற்பு அல்லது மருத்துவரை அணுகவும்." :
                            "You do not have an active Inpatient (IPD) admission record at this time.");
                }
            } else if (qLower.contains("bill") || qLower.contains("payment") || qLower.contains("invoice") ||
                       qLower.contains("fee") || qLower.contains("cost") || qLower.contains("கட்டணம்") ||
                       qLower.contains("ரசீது") || qLower.contains("பணம்")) {
                category = "BILLING";
                title = isTa ? "மருத்துவமனை கட்டணம் & ரசீது (Billing & Invoices)" : "Billing, Invoices & Payment Summary";
                if (isTa) {
                    resp.append("தங்களின் மருத்துவமனை கட்டண விவரங்கள்:\\n");
                    resp.append("• ஆலோசனைக் கட்டணம் மற்றும் மருந்தக பில்களை வரவேற்பு கவுண்டர் அல்லது ஆன்லைன் வழியாக செலுத்தலாம்.\\n");
                    resp.append("• கட்டண ரசீதுகளை 'இன்வாய்ஸ்' பக்கத்தில் பதிவிறக்கம் செய்து கொள்ளலாம்.");
                } else {
                    resp.append("Hospital Billing & Invoice Overview:\\n");
                    resp.append("• Consultation fees, pharmacy bills, and lab tests can be cleared at the Reception Desk or online.\\n");
                    resp.append("• Official receipts with QR verification are downloadable in your Invoices tab.");
                }
            } else {
                title = isTa ? "நிராமயா நோயாளி உதவி மையம் (Patient Assistant)" : "Niramaya Patient Assistant Guidance";
                if (isTa) {
                    resp.append("வணக்கம்! நிராமயா மருத்துவமனை நோயாளி உதவியாளர்:\\n");
                    resp.append("• மருத்துவர் முன்பதிவு மற்றும் வரிசை நிலையை அறியலாம்.\\n");
                    resp.append("• ஆய்வக சோதனைகள் மற்றும் முடிவுகளை சரிபார்க்கலாம்.\\n");
                    resp.append("• மருந்தக மருந்துகள் மற்றும் படுக்கை நிலையை அறியலாம்.\\n");
                    resp.append("• மருத்துவமனை நேரங்கள்: புறநோயாளிகள் பிரிவு (OPD) காலை 8:00 - இரவு 8:00 மணி வரை. அவசர சிகிச்சை 24x7 இயங்கும்.");
                } else {
                    resp.append("Welcome! Niramaya Patient Assistant can help you with:\\n");
                    resp.append("• Doctor appointments and live queue position tracking.\\n");
                    resp.append("• Laboratory test bookings and ready reports.\\n");
                    resp.append("• Pharmacy prescriptions and dispensing progress.\\n");
                    resp.append("• Hospital Timings: OPD 8:00 AM - 8:00 PM, 24x7 Emergency Services.");
                }
            }

            // Append Safety & Clinical Disclaimer
            String disclaimer = isTa ?
                    "\\n\\nℹ️ வழிகாட்டுதல் குறிப்பு: இந்த உதவியாளர் நிர்வாக விவரங்களை மட்டுமே வழங்கும்; மருத்துவரின் நேரடி பரிசோதனைக்கு மாற்றாகாது (Clinical Disclaimer)." :
                    "\\n\\nℹ️ Clinical Disclaimer: This assistant provides administrative guidance and does not replace professional clinical diagnosis.";
            resp.append(disclaimer);

            send(exchange, 200, "application/json", String.format(
                    "{\"success\":true,\"isEmergency\":false,\"category\":\"%s\",\"title\":\"%s\",\"response\":\"%s\",\"reply\":\"%s\",\"disclaimer\":\"%s\",\"language\":\"%s\"}",
                    escape(category), escape(title), escape(resp.toString()), escape(resp.toString()), escape(disclaimer.trim()), escape(lang)));
        }
    }
}


