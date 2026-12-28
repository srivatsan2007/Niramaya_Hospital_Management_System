package com.hospital.dao;

import com.hospital.model.Appointment;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * DAO for Appointment persistence using PreparedStatements.
 */
public class AppointmentDAO {

    // ---------------------------------------------------------------------
    // Doctor identity + date helpers
    // Patients book with doctorId = id OR email OR name, and dates arrive as
    // "Today", "2026-10-19" or "04 Nov 2026 (Wed)". These helpers make the
    // doctor-side queries tolerant of all of those.
    // ---------------------------------------------------------------------
    private static String stripDr(String n) {
        return n == null ? "" : n.toLowerCase().replaceAll("^dr\\.?\\s*", "").replaceAll("\\s*\\(.*?\\)\\s*$", "").trim();
    }

    /** Every identifier (id, email, name) a doctor may have been stored under. */
    private java.util.Set<String> resolveDoctorKeys(Connection conn, String ref) {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        if (ref == null || ref.trim().isEmpty()) return keys;
        String r = ref.trim();
        keys.add(r.toLowerCase());
        String sql = "SELECT doctor_id, email, name, doctor_name FROM doctors WHERE LOWER(doctor_id) = ? OR LOWER(email) = ? OR LOWER(name) = ? OR LOWER(doctor_name) = ? OR LOWER(name) LIKE ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            String lr = r.toLowerCase();
            ps.setString(1, lr); ps.setString(2, lr); ps.setString(3, lr); ps.setString(4, lr);
            ps.setString(5, "%" + stripDr(r) + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    for (String c : new String[]{"doctor_id", "email", "name", "doctor_name"}) {
                        String v = rs.getString(c);
                        if (v != null && !v.trim().isEmpty()) keys.add(v.trim().toLowerCase());
                    }
                }
            }
        } catch (SQLException ignored) {}
        return keys;
    }

    private List<Appointment> queryByDoctor(String doctorRef, String extraWhere) {
        List<Appointment> list = new ArrayList<>();
        if (doctorRef == null || doctorRef.trim().isEmpty()) return list;
        try (Connection conn = DBConnection.getConnection()) {
            java.util.Set<String> keys = resolveDoctorKeys(conn, doctorRef);
            if (keys.isEmpty()) return list;
            StringBuilder ph = new StringBuilder();
            for (int i = 0; i < keys.size(); i++) ph.append(i == 0 ? "?" : ",?");
            StringBuilder like = new StringBuilder();
            java.util.List<String> likeVals = new ArrayList<>();
            for (String k : keys) {
                String n = stripDr(k);
                if (n.length() >= 4 && !n.contains("@") && !k.matches("(?i)doc\\d+")) {
                    like.append(" OR LOWER(doctor_name) LIKE ?");
                    likeVals.add("%" + n + "%");
                }
            }
            String sql = "SELECT * FROM appointments WHERE (LOWER(doctor_id) IN (" + ph + ") OR LOWER(doctor_name) IN (" + ph + ")" + like + ")"
                    + (extraWhere == null ? "" : " AND " + extraWhere) + " ORDER BY appointment_date DESC";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int idx = 1;
                for (String k : keys) ps.setString(idx++, k);
                for (String k : keys) ps.setString(idx++, k);
                for (String v : likeVals) ps.setString(idx++, v);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) list.add(mapResultSetToAppointment(rs));
                }
            }
        } catch (SQLException e) {
            System.err.println("Error fetching doctor appointments: " + e.getMessage());
        }
        return list;
    }

    /** Parses "Today", "2026-10-19", "04 Nov 2026", "04 Nov 2026 (Wed)", "4 Nov 2026". Returns null if unknown. */
    static java.time.LocalDate parseApptDate(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        if (t.equalsIgnoreCase("today")) return java.time.LocalDate.now();
        if (t.equalsIgnoreCase("tomorrow")) return java.time.LocalDate.now().plusDays(1);
        t = t.replaceAll("\\s*\\(.*?\\)\\s*$", "").replace(",", "").replace("Sept", "Sep").trim();
        try { return java.time.LocalDate.parse(t.length() > 10 ? t.substring(0, 10) : t); } catch (Exception ignored) {}
        String[] fmts = {"dd MMM yyyy", "d MMM yyyy", "dd-MM-yyyy", "dd/MM/yyyy", "MMM dd yyyy"};
        for (String f : fmts) {
            try { return java.time.LocalDate.parse(t, java.time.format.DateTimeFormatter.ofPattern(f, java.util.Locale.ENGLISH)); } catch (Exception ignored) {}
        }
        return null;
    }

    public boolean createAppointment(Appointment appt) {
        if (appt == null || appt.getAppointmentId() == null || appt.getAppointmentId().trim().isEmpty()) {
            return false;
        }
        String apptId = appt.getAppointmentId().trim();
        String pName = appt.getPatientName() != null && !appt.getPatientName().trim().isEmpty() ? appt.getPatientName().trim() : "Patient";
        String docName = appt.getDoctorName() != null && !appt.getDoctorName().trim().isEmpty() ? appt.getDoctorName().trim() : "Dr. Medical Officer";
        String apptType = appt.getAppointmentType() != null ? appt.getAppointmentType() : "Online Booking";
        String status = appt.getStatus() != null ? appt.getStatus() : "Confirmed";
        String payStatus = appt.getPaymentStatus() != null ? appt.getPaymentStatus() : "Paid";

        String alt1 = apptId.startsWith("#") ? apptId.substring(1) : "#" + apptId;
        String alt2 = apptId.replace("#", "");

        try (Connection conn = DBConnection.getConnection()) {
            // 1. Resolve patient name if generic
            if (("Patient".equalsIgnoreCase(pName) || pName.toLowerCase().startsWith("patient ")) && appt.getPatientId() != null && !appt.getPatientId().isEmpty()) {
                try (PreparedStatement psP = conn.prepareStatement("SELECT name FROM patients WHERE patient_id = ? OR email = ? LIMIT 1")) {
                    psP.setString(1, appt.getPatientId());
                    psP.setString(2, appt.getPatientId());
                    try (ResultSet rsP = psP.executeQuery()) {
                        if (rsP.next() && rsP.getString("name") != null && !rsP.getString("name").trim().isEmpty()) {
                            pName = rsP.getString("name").trim();
                        }
                    }
                } catch (Exception ignored) {}
            }

            // 2. Resolve doctor name if generic
            if (("Doctor".equalsIgnoreCase(docName) || docName.contains("Attending") || docName.contains("Consulting")) && appt.getDoctorId() != null && !appt.getDoctorId().isEmpty()) {
                try (PreparedStatement psD = conn.prepareStatement("SELECT name FROM doctors WHERE doctor_id = ? OR email = ? LIMIT 1")) {
                    psD.setString(1, appt.getDoctorId());
                    psD.setString(2, appt.getDoctorId());
                    try (ResultSet rsD = psD.executeQuery()) {
                        if (rsD.next() && rsD.getString("name") != null && !rsD.getString("name").trim().isEmpty()) {
                            docName = rsD.getString("name").trim();
                        }
                    }
                } catch (Exception ignored) {}
            }

            // 3. Check if appointment exists
            boolean exists = false;
            String checkSql = "SELECT COUNT(*) FROM appointments WHERE appointment_id = ? OR appointment_id = ? OR appointment_id = ?";
            try (PreparedStatement psCheck = conn.prepareStatement(checkSql)) {
                psCheck.setString(1, apptId);
                psCheck.setString(2, alt1);
                psCheck.setString(3, alt2);
                try (ResultSet rs = psCheck.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        exists = true;
                    }
                }
            }

            if (exists) {
                String updateSql = "UPDATE appointments SET patient_id = ?, patient_name = ?, doctor_id = ?, doctor_name = ?, department = ?, appointment_date = ?, appointment_time = ?, status = ?, payment_status = ?, appointment_type = ? WHERE appointment_id = ? OR appointment_id = ? OR appointment_id = ?";
                try (PreparedStatement psUp = conn.prepareStatement(updateSql)) {
                    psUp.setString(1, appt.getPatientId());
                    psUp.setString(2, pName);
                    psUp.setString(3, appt.getDoctorId());
                    psUp.setString(4, docName);
                    psUp.setString(5, appt.getDepartment());
                    psUp.setString(6, appt.getAppointmentDate());
                    psUp.setString(7, appt.getAppointmentTime());
                    psUp.setString(8, status);
                    psUp.setString(9, payStatus);
                    psUp.setString(10, apptType);
                    psUp.setString(11, apptId);
                    psUp.setString(12, alt1);
                    psUp.setString(13, alt2);
                    return psUp.executeUpdate() > 0;
                }
            } else {
                String insertSql = "INSERT INTO appointments (appointment_id, patient_id, patient_name, doctor_id, doctor_name, department, appointment_date, appointment_time, status, payment_status, appointment_type) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement psIns = conn.prepareStatement(insertSql)) {
                    psIns.setString(1, apptId);
                    psIns.setString(2, appt.getPatientId());
                    psIns.setString(3, pName);
                    psIns.setString(4, appt.getDoctorId());
                    psIns.setString(5, docName);
                    psIns.setString(6, appt.getDepartment());
                    psIns.setString(7, appt.getAppointmentDate());
                    psIns.setString(8, appt.getAppointmentTime());
                    psIns.setString(9, status);
                    psIns.setString(10, payStatus);
                    psIns.setString(11, apptType);
                    return psIns.executeUpdate() > 0;
                }
            }
        } catch (SQLException e) {
            System.err.println("Error saving appointment: " + e.getMessage());
            return false;
        }
    }

    public boolean isSlotBooked(String doctorIdOrName, String date, String time, String excludeApptId) {
        if (doctorIdOrName == null || date == null || time == null) return false;
        String doc = doctorIdOrName.trim().toLowerCase();
        String excl = excludeApptId != null ? excludeApptId.trim() : "";
        String altExcl1 = excl.startsWith("#") ? excl.substring(1) : "#" + excl;
        String altExcl2 = excl.replace("#", "");
        String sql = "SELECT COUNT(*) FROM appointments WHERE (LOWER(doctor_id) = ? OR LOWER(doctor_name) = ? OR LOWER(doctor_name) LIKE ?) AND (appointment_date = ? OR (LOWER(?) = 'today' AND (LOWER(appointment_date) = 'today' OR SUBSTR(created_at,1,10) = ?))) AND appointment_time = ? AND UPPER(status) NOT IN ('CANCELLED', 'REJECTED') AND (appointment_id != ? AND appointment_id != ? AND appointment_id != ?)";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            String todayStr = java.time.LocalDate.now().toString();
            ps.setString(1, doc);
            ps.setString(2, doc);
            ps.setString(3, "%" + doc + "%");
            ps.setString(4, date);
            ps.setString(5, date);
            ps.setString(6, todayStr);
            ps.setString(7, time);
            ps.setString(8, excl);
            ps.setString(9, altExcl1);
            ps.setString(10, altExcl2);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1) > 0;
                }
            }
        } catch (SQLException e) {
            System.err.println("Error checking slot booking: " + e.getMessage());
        }
        return false;
    }

    public boolean isSlotBooked(String doctorIdOrName, String date, String time) {
        return isSlotBooked(doctorIdOrName, date, time, null);
    }

    public boolean updateAppointmentStatus(String appointmentId, String status) {
        String sql = "UPDATE appointments SET status = ? WHERE appointment_id = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status);
            ps.setString(2, appointmentId);

            int rows = ps.executeUpdate();
            return rows > 0;
        } catch (SQLException e) {
            System.err.println("Error updating appointment status: " + e.getMessage());
            return false;
        }
    }

    /**
     * Doctor acknowledges & approves appointment.
     */
    public boolean approveAppointment(String appointmentId, String doctorId) {
        boolean ok = updateAppointmentStatus(appointmentId, "Confirmed");
        if (ok) {
            try (Connection conn = DBConnection.getConnection()) {
                String logId = "LOG-" + (100000 + new java.util.Random().nextInt(900000));
                String nowStr = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
                String logSql = "INSERT INTO activity_logs (log_id, user_id, user_name, role, module, action, status, ip_address, created_at) VALUES (?, ?, 'Doctor', 'Doctor', 'APPOINTMENTS', ?, 'Success', '127.0.0.1', ?)";
                try (PreparedStatement psLog = conn.prepareStatement(logSql)) {
                    psLog.setString(1, logId);
                    psLog.setString(2, doctorId != null ? doctorId : "DOC");
                    psLog.setString(3, "Doctor accepted & approved appointment " + appointmentId);
                    psLog.setString(4, nowStr);
                    psLog.executeUpdate();
                }
            } catch (Exception ignored) {}
        }
        return ok;
    }

    /**
     * Patient or Doctor cancels an appointment.
     */
    public boolean cancelAppointment(String appointmentId, String cancelledBy, String reason) {
        boolean ok = updateAppointmentStatus(appointmentId, "Cancelled");
        if (ok) {
            try (Connection conn = DBConnection.getConnection()) {
                // Also update online_consultation if exists
                try (PreparedStatement ps2 = conn.prepareStatement("UPDATE online_consultation SET meeting_status = 'Cancelled' WHERE appointment_id = ?")) {
                    ps2.setString(1, appointmentId);
                    ps2.executeUpdate();
                } catch (Exception ignored) {}

                String logId = "LOG-" + (100000 + new java.util.Random().nextInt(900000));
                String nowStr = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
                String logSql = "INSERT INTO activity_logs (log_id, user_id, user_name, role, module, action, status, ip_address, created_at) VALUES (?, ?, ?, ?, 'APPOINTMENTS', ?, 'Success', '127.0.0.1', ?)";
                try (PreparedStatement psLog = conn.prepareStatement(logSql)) {
                    psLog.setString(1, logId);
                    psLog.setString(2, cancelledBy != null ? cancelledBy : "System");
                    psLog.setString(3, cancelledBy != null ? cancelledBy : "User");
                    psLog.setString(4, "Patient/Doctor");
                    psLog.setString(5, "Cancelled appointment " + appointmentId + (reason != null && !reason.isEmpty() ? " (Reason: " + reason + ")" : ""));
                    psLog.setString(6, nowStr);
                    psLog.executeUpdate();
                }
            } catch (Exception ignored) {}
        }
        return ok;
    }


    /**
     * All appointments for a doctor, matched by doctor id, email OR name
     * (whatever the booking was stored under). Newest first.
     */
    public List<Appointment> getAppointmentsByDoctor(String doctorIdOrEmail) {
        return queryByDoctor(doctorIdOrEmail, null);
    }

    /**
     * Get appointments for a specific patient.
     */
    public List<Appointment> getAppointmentsByPatient(String patientId) {
        List<Appointment> list = new ArrayList<>();
        String sql = "SELECT * FROM appointments WHERE patient_id = ? ORDER BY appointment_date DESC";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, patientId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapResultSetToAppointment(rs));
                }
            }
        } catch (SQLException e) {
            System.err.println("Error fetching patient appointments: " + e.getMessage());
        }
        return list;
    }

    public boolean markAppointmentCompleted(String appointmentId) {
        return updateAppointmentStatus(appointmentId, "COMPLETED");
    }

    public List<Appointment> getTodaysAppointments() {
        List<Appointment> list = new ArrayList<>();
        String todayStr = java.time.LocalDate.now().toString(); // e.g. 2026-08-05
        String sql;
        if (DBConnection.isPostgreSQL()) {
            sql = "SELECT * FROM appointments WHERE (appointment_date = CURRENT_DATE::text OR appointment_date = ? OR LOWER(appointment_date) = 'today') AND UPPER(status) NOT IN ('COMPLETED', 'CANCELLED') ORDER BY appointment_time ASC, created_at DESC";
        } else {
            sql = "SELECT * FROM appointments WHERE (appointment_date = ? OR LOWER(appointment_date) = 'today' OR SUBSTR(created_at,1,10) = ?) AND UPPER(status) NOT IN ('COMPLETED', 'CANCELLED') ORDER BY appointment_time ASC, created_at DESC";
        }
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, todayStr);
            if (!DBConnection.isPostgreSQL()) {
                ps.setString(2, todayStr);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapResultSetToAppointment(rs));
                }
            }
        } catch (SQLException e) {
            System.err.println("Error fetching today's appointments: " + e.getMessage());
        }
        return list;
    }

    public List<Appointment> getAppointmentHistory() {
        List<Appointment> list = new ArrayList<>();
        String sql = "SELECT * FROM appointments WHERE UPPER(status) = 'COMPLETED' OR UPPER(status) = 'CANCELLED' OR appointment_date < CURRENT_DATE::text ORDER BY updated_at DESC, appointment_date DESC";
        if (!DBConnection.isPostgreSQL()) {
            sql = "SELECT * FROM appointments WHERE UPPER(status) = 'COMPLETED' OR UPPER(status) = 'CANCELLED' ORDER BY updated_at DESC, appointment_date DESC";
        }
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapResultSetToAppointment(rs));
            }
        } catch (SQLException e) {
            System.err.println("Error fetching appointment history: " + e.getMessage());
        }
        return list;
    }

    /**
     * Doctor's live queue: every non-completed / non-cancelled appointment that falls on today
     * (any stored date format) plus anything still in "Today" form. Sorted by slot time.
     */
    public List<Appointment> getTodaysPatientsForDoctor(String doctorIdOrEmail) {
        java.time.LocalDate today = java.time.LocalDate.now();
        List<Appointment> out = new ArrayList<>();
        for (Appointment a : queryByDoctor(doctorIdOrEmail, "UPPER(status) NOT IN ('COMPLETED', 'COMPLETED_CONSULTATION', 'CANCELLED', 'REJECTED')")) {
            java.time.LocalDate d = parseApptDate(a.getAppointmentDate());
            if (d != null && d.equals(today)) out.add(a);
        }
        out.sort((x, y) -> String.valueOf(x.getAppointmentTime()).compareToIgnoreCase(String.valueOf(y.getAppointmentTime())));
        return out;
    }

    public List<Appointment> getCompletedConsultationsForDoctor(String doctorIdOrEmail) {
        // Completed visits plus any visit from an earlier day move to Completed History automatically.
        java.time.LocalDate today = java.time.LocalDate.now();
        List<Appointment> out = new ArrayList<>();
        for (Appointment a : queryByDoctor(doctorIdOrEmail, "UPPER(COALESCE(status, '')) NOT IN ('REJECTED')")) {
            String st = a.getStatus() == null ? "" : a.getStatus().toUpperCase();
            boolean completed = st.contains("COMPLETED");
            java.time.LocalDate d = parseApptDate(a.getAppointmentDate());
            boolean pastDay = d != null && d.isBefore(today);
            if (completed || pastDay) out.add(a);
        }
        return out;
    }

    public List<Appointment> getTodaysAppointmentsForPatient(String patientId) {
        List<Appointment> list = new ArrayList<>();
        if (patientId == null || patientId.trim().isEmpty()) return list;
        String todayStr = java.time.LocalDate.now().toString(); // e.g. 2026-10-16
        String cleanId = patientId.trim();
        String dayMonth = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("d MMM")); // e.g. 16 Oct

        String sql;
        if (DBConnection.isPostgreSQL()) {
            sql = "SELECT * FROM appointments WHERE (patient_id = ? OR patient_id = (SELECT patient_id FROM patients WHERE email = ? LIMIT 1)) " +
                  "AND (appointment_date = CURRENT_DATE::text OR appointment_date = ? OR appointment_date LIKE ? OR LOWER(appointment_date) = 'today' OR SUBSTR(created_at,1,10) = ? OR UPPER(status) = 'CONFIRMED' OR LOWER(payment_status) LIKE '%paid%') " +
                  "AND UPPER(status) NOT IN ('COMPLETED', 'CANCELLED') ORDER BY appointment_time ASC, created_at DESC";
        } else {
            sql = "SELECT * FROM appointments WHERE (patient_id = ? OR patient_id = (SELECT patient_id FROM patients WHERE email = ? LIMIT 1)) " +
                  "AND (appointment_date = ? OR appointment_date LIKE ? OR LOWER(appointment_date) = 'today' OR SUBSTR(created_at,1,10) = ? OR UPPER(status) = 'CONFIRMED' OR LOWER(payment_status) LIKE '%paid%') " +
                  "AND UPPER(status) NOT IN ('COMPLETED', 'CANCELLED') ORDER BY appointment_time ASC, created_at DESC";
        }
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, cleanId);
            ps.setString(2, cleanId);
            ps.setString(3, todayStr);
            ps.setString(4, "%" + dayMonth + "%");
            ps.setString(5, todayStr);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapResultSetToAppointment(rs));
                }
            }
        } catch (SQLException e) {
            System.err.println("Error fetching patient today's appointments: " + e.getMessage());
        }

        // Resilient fallback: If no rows matched today query, retrieve active uncancelled bookings for this patient
        if (list.isEmpty()) {
            String fallbackSql = "SELECT * FROM appointments WHERE (patient_id = ? OR patient_id = (SELECT patient_id FROM patients WHERE email = ? LIMIT 1)) AND UPPER(status) NOT IN ('COMPLETED', 'CANCELLED') ORDER BY appointment_date DESC";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(fallbackSql)) {
                ps.setString(1, cleanId);
                ps.setString(2, cleanId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(mapResultSetToAppointment(rs));
                    }
                }
            } catch (SQLException e) {
                System.err.println("Error in fallback patient appointments query: " + e.getMessage());
            }
        }
        return list;
    }

    public List<Appointment> getCompletedAppointmentsForPatient(String patientId) {
        List<Appointment> list = new ArrayList<>();
        if (patientId == null || patientId.trim().isEmpty()) return list;
        String todayStr = java.time.LocalDate.now().toString();
        String sql = "SELECT * FROM appointments WHERE patient_id = ? AND (UPPER(status) IN ('COMPLETED', 'CANCELLED') OR appointment_date < CURRENT_DATE::text) ORDER BY updated_at DESC, appointment_date DESC";
        if (!DBConnection.isPostgreSQL()) {
            sql = "SELECT * FROM appointments WHERE patient_id = ? AND (UPPER(status) IN ('COMPLETED', 'CANCELLED') OR appointment_date < ?) ORDER BY updated_at DESC, appointment_date DESC";
        }
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, patientId.trim());
            if (!DBConnection.isPostgreSQL()) {
                ps.setString(2, todayStr);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapResultSetToAppointment(rs));
                }
            }
        } catch (SQLException e) {
            System.err.println("Error fetching patient completed appointments: " + e.getMessage());
        }
        return list;
    }

    public List<Appointment> getUnpaidAppointments() {
        List<Appointment> list = new ArrayList<>();
        String sql = "SELECT * FROM appointments WHERE (" +
                     "LOWER(COALESCE(payment_status, '')) IN ('unpaid', 'pending', 'pending counter', 'offline', 'offline (pay at desk)', 'payment pending', 'pay at desk', 'pending approval') " +
                     "OR (LOWER(COALESCE(payment_status, '')) NOT LIKE '%paid%' AND LOWER(COALESCE(payment_status, '')) != 'paid') " +
                     "OR (LOWER(COALESCE(payment_status, '')) LIKE '%offline%' AND LOWER(COALESCE(payment_status, '')) NOT LIKE '%counter verified%') " +
                     ") AND LOWER(COALESCE(payment_status, '')) NOT LIKE '%paid via%' " +
                     "AND LOWER(COALESCE(payment_status, '')) != 'paid' " +
                     "AND UPPER(COALESCE(status, '')) NOT IN ('CANCELLED', 'REJECTED') " +
                     "ORDER BY appointment_date DESC, created_at DESC";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Appointment a = mapResultSetToAppointment(rs);
                // Relational lookup for patient name if generic
                if (a.getPatientName() == null || a.getPatientName().trim().isEmpty() || "Patient".equalsIgnoreCase(a.getPatientName()) || a.getPatientName().toLowerCase().startsWith("patient pt")) {
                    try (PreparedStatement psP = conn.prepareStatement("SELECT name FROM patients WHERE patient_id = ? OR email = ? LIMIT 1")) {
                        psP.setString(1, a.getPatientId());
                        psP.setString(2, a.getPatientId());
                        try (ResultSet rsP = psP.executeQuery()) {
                            if (rsP.next() && rsP.getString("name") != null && !rsP.getString("name").trim().isEmpty()) {
                                a.setPatientName(rsP.getString("name").trim());
                            }
                        }
                    } catch (Exception ignored) {}
                }
                // Relational lookup for doctor name if generic
                if (a.getDoctorName() == null || a.getDoctorName().trim().isEmpty() || a.getDoctorName().contains("Attending") || a.getDoctorName().contains("Consulting")) {
                    try (PreparedStatement psD = conn.prepareStatement("SELECT name FROM doctors WHERE doctor_id = ? OR email = ? LIMIT 1")) {
                        psD.setString(1, a.getDoctorId());
                        psD.setString(2, a.getDoctorId());
                        try (ResultSet rsD = psD.executeQuery()) {
                            if (rsD.next() && rsD.getString("name") != null && !rsD.getString("name").trim().isEmpty()) {
                                a.setDoctorName(rsD.getString("name").trim());
                            }
                        }
                    } catch (Exception ignored) {}
                }
                list.add(a);
            }
        } catch (SQLException e) {
            System.err.println("Error fetching unpaid appointments: " + e.getMessage());
        }
        return list;
    }

    public List<Appointment> getAllAppointments() {
        List<Appointment> list = new ArrayList<>();
        String sql = "SELECT * FROM appointments ORDER BY appointment_date DESC";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapResultSetToAppointment(rs));
            }
        } catch (SQLException e) {
            System.err.println("Error fetching all appointments: " + e.getMessage());
        }
        return list;
    }

    public boolean markAppointmentPaidAtCounter(String appointmentId, String paymentMode) {
        if (appointmentId == null || appointmentId.trim().isEmpty()) return false;
        String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String alt1 = appointmentId.startsWith("#") ? appointmentId.substring(1) : "#" + appointmentId;
        String alt2 = appointmentId.replace("#", "");
        String updateSql = "UPDATE appointments SET payment_status = 'Paid', status = 'Confirmed' WHERE appointment_id = ? OR appointment_id = ? OR appointment_id = ?";
        
        try (Connection conn = DBConnection.getConnection()) {
            String patientId = "";
            String doctorName = "";
            double fee = 800.0;

            // 1. Fetch appointment details
            try (PreparedStatement psSelect = conn.prepareStatement("SELECT * FROM appointments WHERE appointment_id = ? OR appointment_id = ? OR appointment_id = ? LIMIT 1")) {
                psSelect.setString(1, appointmentId);
                psSelect.setString(2, alt1);
                psSelect.setString(3, alt2);
                try (ResultSet rs = psSelect.executeQuery()) {
                    if (rs.next()) {
                        patientId = rs.getString("patient_id");
                        doctorName = rs.getString("doctor_name");
                    }
                }
            }

            // 2. Update Appointment to Paid
            int rows = 0;
            try (PreparedStatement psUpdate = conn.prepareStatement(updateSql)) {
                psUpdate.setString(1, appointmentId);
                psUpdate.setString(2, alt1);
                psUpdate.setString(3, alt2);
                rows = psUpdate.executeUpdate();
            }

            if (rows == 0) {
                String todayStr = java.time.LocalDate.now().toString();
                String finalPid = !patientId.isEmpty() ? patientId : "PT100842";
                String finalDoc = !doctorName.isEmpty() ? doctorName : "Dr. Medical Officer";
                Appointment newAppt = new Appointment(appointmentId, finalPid, "DOC10084", finalDoc, "General Medicine", todayStr, "10:00 AM", "Confirmed", "Paid");
                createAppointment(newAppt);
            }

            // Sync appointment_assignments if present
            try (PreparedStatement psAsn = conn.prepareStatement("UPDATE appointment_assignments SET status = 'Assigned' WHERE (appointment_id = ? OR appointment_id = ? OR appointment_id = ?) AND UPPER(status) NOT IN ('VITALS_COMPLETED', 'COMPLETED')")) {
                psAsn.setString(1, appointmentId);
                psAsn.setString(2, alt1);
                psAsn.setString(3, alt2);
                psAsn.executeUpdate();
            } catch (Exception ignored) {}

            // 3. Insert into Billing table
            try {
                String billId = "INV-" + (100000 + new java.util.Random().nextInt(900000));
                String payModeStr = (paymentMode != null && !paymentMode.trim().isEmpty()) ? paymentMode : "Counter Cash/UPI";
                String insertBill = "INSERT INTO billing (bill_id, patient_id, bill_type, total_amount, paid_amount, payment_status, payment_method, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'Paid', ?, ?, ?)";
                try (PreparedStatement psBill = conn.prepareStatement(insertBill)) {
                    psBill.setString(1, billId);
                    psBill.setString(2, patientId.isEmpty() ? "PT100842" : patientId);
                    psBill.setString(3, "OPD Consultation - " + (doctorName.isEmpty() ? "Medical Officer" : doctorName));
                    psBill.setDouble(4, fee);
                    psBill.setDouble(5, fee);
                    psBill.setString(6, payModeStr);
                    psBill.setString(7, nowStr);
                    psBill.setString(8, nowStr);
                    psBill.executeUpdate();
                }
            } catch (Exception billEx) {
                System.err.println("Notice: Billing entry creation: " + billEx.getMessage());
            }

            // 4. Log to activity logs
            try {
                String logId = "LOG-" + (100000 + new java.util.Random().nextInt(900000));
                String logSql = "INSERT INTO activity_logs (log_id, user_id, user_name, role, module, action, status, ip_address, created_at) VALUES (?, 'srivatsanrterm28j@gmail.com', 'Hospital Admin', 'Administrator', 'BILLING_COUNTER', ?, 'Success', '127.0.0.1', ?)";
                try (PreparedStatement psLog = conn.prepareStatement(logSql)) {
                    psLog.setString(1, logId);
                    psLog.setString(2, "Counter Payment Collected & Verified for " + patientId + " (" + appointmentId + ")");
                    psLog.setString(3, nowStr);
                    psLog.executeUpdate();
                }
            } catch (Exception logEx) {
                System.err.println("Notice: Log creation: " + logEx.getMessage());
            }

            return true;
        } catch (SQLException e) {
            System.err.println("Error marking appointment paid at counter: " + e.getMessage());
            return false;
        }
    }


    private Appointment mapResultSetToAppointment(ResultSet rs) throws SQLException {
        String patientName = "";
        try {
            patientName = rs.getString("patient_name");
        } catch (Exception ignored) {}
        if (patientName == null || patientName.trim().isEmpty() || "Patient".equalsIgnoreCase(patientName.trim())) {
            try {
                String pid = rs.getString("patient_id");
                if (pid != null && !pid.isEmpty()) {
                    try (PreparedStatement psP = rs.getStatement().getConnection().prepareStatement("SELECT name FROM patients WHERE patient_id = ? LIMIT 1")) {
                        psP.setString(1, pid);
                        try (ResultSet rsP = psP.executeQuery()) {
                            if (rsP.next()) {
                                String dbName = rsP.getString("name");
                                if (dbName != null && !dbName.trim().isEmpty()) {
                                    patientName = dbName.trim();
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        if (patientName == null || patientName.trim().isEmpty()) {
            patientName = "Patient";
        }

        String doctorName = "";
        try {
            doctorName = rs.getString("doctor_name");
        } catch (Exception ignored) {}
        if (doctorName == null || doctorName.trim().isEmpty() || doctorName.toLowerCase().contains("attending")) {
            try {
                String docId = rs.getString("doctor_id");
                if (docId != null && !docId.isEmpty()) {
                    try (PreparedStatement psD = rs.getStatement().getConnection().prepareStatement("SELECT name, doctor_name FROM doctors WHERE doctor_id = ? LIMIT 1")) {
                        psD.setString(1, docId);
                        try (ResultSet rsD = psD.executeQuery()) {
                            if (rsD.next()) {
                                String dName = rsD.getString("name");
                                if (dName == null || dName.isEmpty()) dName = rsD.getString("doctor_name");
                                if (dName != null && !dName.trim().isEmpty()) {
                                    doctorName = dName.trim();
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        if (doctorName == null || doctorName.trim().isEmpty()) {
            doctorName = "Consulting Doctor";
        }

        String apptType = "Online Booking";
        try {
            apptType = rs.getString("appointment_type");
        } catch (Exception ignored) {}
        if (apptType == null || apptType.trim().isEmpty()) {
            String id = rs.getString("appointment_id");
            if (id != null && (id.startsWith("WLK-") || id.startsWith("#WLK-") || id.toLowerCase().contains("walk"))) {
                apptType = "Walk-in";
            } else {
                apptType = "Online Booking";
            }
        }

        return new Appointment(
            rs.getString("appointment_id"),
            rs.getString("patient_id"),
            patientName,
            rs.getString("doctor_id"),
            doctorName,
            rs.getString("department"),
            rs.getString("appointment_date"),
            rs.getString("appointment_time"),
            rs.getString("status"),
            rs.getString("payment_status"),
            apptType
        );
    }
}
