package com.hospital.service;

import com.hospital.dao.AdminDAO;
import com.hospital.dao.DoctorDAO;
import com.hospital.dao.LabBookingDAO;
import com.hospital.dao.LabReportDAO;
import com.hospital.dao.MedicineDAO;
import com.hospital.dao.PatientDAO;
import com.hospital.dao.PharmacyOrderDAO;
import com.hospital.dao.PrescriptionDAO;
import com.hospital.dao.StaffDAO;
import com.hospital.model.Doctor;
import com.hospital.model.LabBooking;
import com.hospital.model.LabReport;
import com.hospital.model.Medicine;
import com.hospital.model.Patient;
import com.hospital.model.PharmacyOrder;
import com.hospital.model.PharmacyOrderItem;
import com.hospital.model.Prescription;
import com.hospital.model.Staff;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Premium, database-driven PDF documents for Niramaya Hospitals.
 * All values are read from the database records passed in / looked up by their IDs.
 * No patient, doctor, medicine, price, test result or approval data is fabricated here.
 */
public class HospitalDocuments {

    // ---- Brand palette -----------------------------------------------------
    static final float[] NAVY   = {0.043f, 0.180f, 0.357f}; // #0B2E5B
    static final float[] BLUE   = {0.040f, 0.302f, 0.651f}; // #0A4DA6
    static final float[] TEAL   = {0.043f, 0.478f, 0.439f}; // #0A7A70
    static final float[] TEAL_L = {0.055f, 0.624f, 0.557f}; // #0E9F8E
    static final float[] INK    = {0.118f, 0.161f, 0.231f};
    static final float[] MUTED  = {0.392f, 0.455f, 0.545f};
    static final float[] LINE   = {0.796f, 0.835f, 0.882f};
    static final float[] SOFT   = {0.945f, 0.965f, 0.980f};
    static final float[] SOFTBLUE = {0.914f, 0.941f, 0.976f};
    static final float[] GREEN  = {0.086f, 0.639f, 0.290f};
    static final float[] RED    = {0.863f, 0.149f, 0.149f};
    static final float[] WHITE  = {1f, 1f, 1f};

    static final float PW = 595f, PH = 842f;
    static final float M = 36f, CW = 523f;

    // ---- Public entry points ----------------------------------------------

    /** Lab / diagnostic report PDF, freshly rendered from the database record. */
    public static byte[] labReportPdf(LabReport report) {
        if (report == null) return new byte[0];
        // Refresh from DB so edits to the record always show in the generated PDF.
        try {
            if (report.getReportId() != null) {
                LabReport fresh = new LabReportDAO().getReportById(report.getReportId());
                if (fresh != null) report = fresh;
            }
        } catch (Exception ignored) {}
        return renderLabReport(report);
    }

    /** Pharmacy tax invoice PDF for an order ID / token (items and metadata are re-read from DB). */
    public static byte[] pharmacyInvoicePdf(String orderId) {
        if (orderId == null || orderId.trim().isEmpty()) return new byte[0];
        try {
            PharmacyOrderDAO dao = new PharmacyOrderDAO();
            PharmacyOrder order = dao.getOrderById(orderId.trim());
            if (order == null) return new byte[0];
            List<PharmacyOrderItem> items = dao.getOrderItems(order.getOrderId());
            if (items.isEmpty() && order.getPharmacyToken() != null) {
                items = dao.getOrderItems(order.getPharmacyToken());
            }
            return renderPharmacyInvoice(order, items, null, null);
        } catch (Exception e) {
            System.err.println("[HospitalDocuments] invoice error: " + e.getMessage());
            return new byte[0];
        }
    }

    /** Pharmacy tax invoice PDF using already loaded order and items. */
    public static byte[] pharmacyInvoicePdf(PharmacyOrder order, List<PharmacyOrderItem> items,
                                            String patientNameFallback, String doctorNameFallback) {
        if (order == null) return new byte[0];
        try {
            // Re-read the order/items so the PDF always matches the database.
            PharmacyOrderDAO dao = new PharmacyOrderDAO();
            PharmacyOrder fresh = dao.getOrderById(order.getOrderId());
            if (fresh != null) order = fresh;
            List<PharmacyOrderItem> freshItems = dao.getOrderItems(order.getOrderId());
            if (freshItems.isEmpty() && order.getPharmacyToken() != null) {
                freshItems = dao.getOrderItems(order.getPharmacyToken());
            }
            if (!freshItems.isEmpty()) items = freshItems;
            return renderPharmacyInvoice(order, items, patientNameFallback, doctorNameFallback);
        } catch (Exception e) {
            System.err.println("[HospitalDocuments] invoice error: " + e.getMessage());
            return new byte[0];
        }
    }

    /** Prescription PDF, freshly rendered from the database record. */
    public static byte[] prescriptionPdf(String prescriptionId) {
        if (prescriptionId == null || prescriptionId.trim().isEmpty()) return new byte[0];
        try {
            Prescription rx = new PrescriptionDAO().getPrescriptionById(prescriptionId.trim());
            if (rx == null) return new byte[0];
            return renderPrescription(rx);
        } catch (Exception e) {
            System.err.println("[HospitalDocuments] prescription error: " + e.getMessage());
            return new byte[0];
        }
    }

    public static byte[] prescriptionPdf(Prescription rx) {
        if (rx == null) return new byte[0];
        return prescriptionPdf(rx.getPrescriptionId());
    }

    // ---- Lab report -------------------------------------------------------
    private static byte[] renderLabReport(LabReport rep) {
        Map<String, String> settings = safeSettings();
        LabReportTemplates.Profile prof = LabReportTemplates.resolve(rep.getTestName());
        boolean findings = prof.isFindings();

        // Enrich patient / doctor data from the database only.
        Patient patient = null;
        try {
            if (notEmpty(rep.getPatientId())) patient = new PatientDAO().getPatientById(rep.getPatientId());
        } catch (Exception ignored) {}
        Doctor doctor = null;
        try {
            if (notEmpty(rep.getDoctorId())) doctor = new DoctorDAO().getDoctorById(rep.getDoctorId());
        } catch (Exception ignored) {}
        LabBooking booking = null;
        try {
            if (notEmpty(rep.getBookingId())) booking = new LabBookingDAO().getBookingById(rep.getBookingId());
        } catch (Exception ignored) {}

        String patientName = firstNonEmpty(rep.getPatientName(), patient != null ? patient.getName() : null,
                booking != null ? booking.getPatientName() : null);
        String patientId = orDash(rep.getPatientId());
        boolean bookingWalkin = booking != null && booking.isWalkin();
        if (bookingWalkin || "WALKIN".equalsIgnoreCase(patientId)) {
            bookingWalkin = true;
            patientId = "Walk-in Customer";
        }
        String age = firstNonEmpty(rep.getPatientAge(), patient != null && patient.getAge() > 0 ? String.valueOf(patient.getAge()) : null);
        String gender = firstNonEmpty(rep.getPatientGender(), patient != null ? patient.getGender() : null);
        String bloodGroup = patient != null ? patient.getBloodGroup() : null;
        String referringDoctor = firstNonEmpty(rep.getDoctorName(),
                doctor != null ? doctor.getName() : null,
                booking != null ? booking.getDoctorName() : null);
        if (referringDoctor != null && (referringDoctor.trim().isEmpty() || referringDoctor.contains("Attending"))) referringDoctor = null;
        String department = firstNonEmpty(rep.getDepartment(),
                doctor != null ? doctor.getDepartment() : null,
                booking != null ? booking.getDepartment() : null);
        String sampleDate = "";
        if (booking != null) {
            sampleDate = firstNonEmpty(booking.getBookingDate(), "") + (notEmpty(booking.getBookingTime()) ? " " + booking.getBookingTime() : "");
        }
        String reportDate = orDash(rep.getReportDate());
        String status = orDash(rep.getStatus());
        String preparedBy = orDash(rep.getUploadedBy());
        String verifiedBy = rep.getVerifiedBy();
        if (!notEmpty(verifiedBy) || verifiedBy.equalsIgnoreCase("Verified by Pathologist")) {
            verifiedBy = "Pending verification";
        }

        final String finalPatientName = orDash(patientName);
        final String finalDoctor = orDash(referringDoctor);
        final String finalDept = orDash(department);
        final String finalSpecimen = orDash(prof.specimen);
        final String finalSampleDate = notEmpty(sampleDate) ? sampleDate : "Not recorded";
        final String finalTest = orDash(rep.getTestName());
        final String title = notEmpty(prof.title) ? prof.title : "DIAGNOSTIC REPORT";
        final String labSection = orDash(prof.labSection);
        final String patientIdFinal = patientId;
        final String ageGender = (notEmpty(age) ? age : "-") + " / " + (notEmpty(gender) ? gender : "-")
                + (notEmpty(bloodGroup) ? "  (" + bloodGroup + ")" : "");

        Flow f = new Flow((c, page, first) -> {
            drawBrandHeader(c, "Laboratory & Diagnostic Department", labSection, settings);
            if (first) return drawTitleBandAndInfoStart(c, title);
            c.text(M, 20, 9f, true, NAVY, orDash(settings.get("hospital_name")) + "  |  " + title + "  |  Report ID: " + orDash(rep.getReportId()));
            return 34f;
        });

        // Info card fields
        String[][] fields = {
                {"Report ID", orDash(rep.getReportId())},
                {"Patient ID", patientIdFinal},
                {"Patient Name", finalPatientName},
                {"Mobile", booking != null && notEmpty(booking.getPatientPhone()) ? booking.getPatientPhone() : "Not recorded"},
                {"Age / Gender", ageGender},
                {"Referring Doctor", finalDoctor},
                {"Department", finalDept},
                {"Sample / Specimen", finalSpecimen},
                {"Sample Collected", finalSampleDate},
                {"Report Date", reportDate},
                {"Report Status", status}
        };
        infoCard(f, fields, 2);

        sectionTitle(f, "Test Results");
        f.ensure(18);
        f.c.text(M, f.y + 10, 9f, true, BLUE, "Investigation: " + finalTest);
        f.y += 16;

        String[] headers = findings
                ? new String[]{"Parameter / Finding", "Observation"}
                : new String[]{"Parameter", "Result", "Unit", "Reference Range", "Status"};
        float[] widths = findings
                ? new float[]{180f, 343f}
                : new float[]{152f, 78f, 78f, 132f, 83f};

        List<TableRow> rows = new ArrayList<>();
        List<LabReportTemplates.Section> sections = LabReportTemplates.buildSections(rep);
        for (LabReportTemplates.Section sec : sections) {
            rows.add(TableRow.section(sec.title));
            for (LabReportTemplates.Row r : sec.rows) {
                if (findings) {
                    rows.add(new TableRow(new String[]{r.param, r.value}));
                } else {
                    rows.add(new TableRow(new String[]{
                            r.param, orDash(r.value), orDash(r.unit), orDash(r.reference), orDash(r.flag)
                    }));
                }
            }
        }
        if (rows.isEmpty()) {
            rows.add(new TableRow(findings
                    ? new String[]{"No findings recorded", "-"}
                    : new String[]{"No test results recorded", "-", "-", "-", "-"}));
        }
        renderTable(f, headers, widths, rows);

        // Interpretation / findings / impression / remarks
        String obs = rep.getObservation();
        String rem = rep.getRemarks();
        if (findings) {
            sectionTitle(f, prof.interpLabel != null && !prof.interpLabel.isEmpty() ? prof.interpLabel : "Findings / Impression");
            paragraph(f, notEmpty(obs) ? obs : "Not recorded", 8.5f, INK, false);
            f.y += 4;
            sectionTitle(f, prof.remarksLabel != null && !prof.remarksLabel.isEmpty() ? prof.remarksLabel : "Remarks");
            paragraph(f, notEmpty(rem) ? rem : "Not recorded", 8.5f, INK, false);
        } else {
            sectionTitle(f, prof.interpLabel != null && !prof.interpLabel.isEmpty() ? prof.interpLabel : "Interpretation");
            paragraph(f, notEmpty(obs) ? obs : "Not recorded", 8.5f, INK, false);
            f.y += 4;
            sectionTitle(f, prof.remarksLabel != null && !prof.remarksLabel.isEmpty() ? prof.remarksLabel : "Laboratory Remarks");
            paragraph(f, notEmpty(rem) ? rem : "Not recorded", 8.5f, INK, false);
        }

        // Optional recommendation stored as a test-data key (never invented).
        Map<String, String> testData = LabReportTemplates.parseTestData(rep.getTestDataJson());
        String recommendation = null;
        for (Map.Entry<String, String> e : testData.entrySet()) {
            String k = e.getKey().toLowerCase();
            if (k.contains("recommend") || k.contains("advice")) {
                if (notEmpty(e.getValue())) { recommendation = e.getValue(); break; }
            }
        }
        if (recommendation != null) {
            f.y += 4;
            sectionTitle(f, "Recommendations");
            paragraph(f, recommendation, 8.5f, INK, false);
        }

        // Verification blocks
        f.ensure(96);
        f.y += 8;
        float sigY = f.y + 42;
        float colW = CW / 3f;
        for (int i = 0; i < 3; i++) {
            float x = M + i * colW;
            f.c.line(x, sigY, x + colW - 18, sigY, 0.8f, NAVY);
        }
        f.c.text(M, sigY + 13, 7f, true, MUTED, "PREPARED BY");
        f.c.text(M + colW, sigY + 13, 7f, true, MUTED, "VERIFIED BY");
        f.c.text(M + 2 * colW, sigY + 13, 7f, true, MUTED, "AUTHORISED SIGNATORY");
        f.c.text(M, sigY + 26, 8.5f, true, NAVY, fit(preparedBy, colW - 22, 8.5f, true));
        f.c.text(M + colW, sigY + 26, 8.5f, true, NAVY, fit(verifiedBy, colW - 22, 8.5f, true));
        f.c.text(M + 2 * colW, sigY + 26, 8.5f, true, NAVY,
                fit(orDash(prof.verifierRole), colW - 22, 8.5f, true));
        f.c.text(M, sigY + 38, 7f, false, MUTED, "Laboratory Technologist");
        f.c.text(M + colW, sigY + 38, 7f, false, MUTED, "Verification Date: " + reportDate);
        f.c.text(M + 2 * colW, sigY + 38, 7f, false, MUTED, orDash(settings.get("hospital_name")));
        f.y = sigY + 48;

        return finish(f, settings);
    }

    // ---- Pharmacy tax invoice --------------------------------------------
    private static byte[] renderPharmacyInvoice(PharmacyOrder order, List<PharmacyOrderItem> items,
                                                String patientNameFallback, String doctorNameFallback) {
        Map<String, String> settings = safeSettings();

        Patient patient = null;
        try {
            if (notEmpty(order.getPatientId())) patient = new PatientDAO().getPatientById(order.getPatientId());
        } catch (Exception ignored) {}
        Doctor doctor = null;
        try {
            if (notEmpty(order.getDoctorId())) doctor = new DoctorDAO().getDoctorById(order.getDoctorId());
            if (doctor == null && patient != null) {
                // fall back to the doctor recorded on the prescription, if any
                Prescription rx = notEmpty(order.getPrescriptionId())
                        ? new PrescriptionDAO().getPrescriptionById(order.getPrescriptionId()) : null;
                if (rx != null && notEmpty(rx.getDoctorId())) doctor = new DoctorDAO().getDoctorById(rx.getDoctorId());
            }
        } catch (Exception ignored) {}

        boolean walkin = order.isWalkin() || "WALKIN".equalsIgnoreCase(order.getPatientId());
        String patientName = firstNonEmpty(walkin ? order.getCustomerName() : null,
                patient != null ? patient.getName() : null, patientNameFallback);
        String doctorName = firstNonEmpty(doctor != null ? doctor.getName() : null, doctorNameFallback);
        if (walkin && !notEmpty(doctorName)) doctorName = "Walk-in Customer";
        String orderId = orDash(order.getOrderId());
        String invoiceNo = order.getOrderId() != null && order.getOrderId().toUpperCase().startsWith("INV-")
                ? order.getOrderId() : "INV-" + orderId.replaceFirst("(?i)^ORD-", "");
        String token = orDash(order.getPharmacyToken());
        String orderDate = orDash(order.getOrderDate());
        String payStatus = orDash(order.getPaymentStatus());
        String payMethod = orDash(order.getPaymentMethod());
        String txnId = notEmpty(order.getTransactionId()) ? order.getTransactionId() : "Not recorded";
        String rxId = walkin ? "Walk-in POS Sale" : orDash(order.getPrescriptionId());
        String patientIdDisplay = walkin ? "Walk-in Customer" : orDash(order.getPatientId());
        String ageGender = "";
        if (patient != null) {
            ageGender = (patient.getAge() > 0 ? patient.getAge() + " Yrs" : "-") + " / "
                    + (notEmpty(patient.getGender()) ? patient.getGender() : "-");
        }

        // Money calculations strictly from the stored invoice and line items.
        double subtotal = 0;
        for (PharmacyOrderItem it : items != null ? items : new ArrayList<PharmacyOrderItem>()) {
            double sub = it.getSubtotal() > 0 ? it.getSubtotal() : it.getUnitPrice() * it.getQuantity();
            subtotal += sub;
        }
        double grandTotal = order.getTotalAmount() > 0 ? order.getTotalAmount() : subtotal;
        double taxTotal = Math.max(0, grandTotal - subtotal);
        double cgst = taxTotal / 2.0;
        double sgst = taxTotal / 2.0;
        boolean paid = payStatus.toLowerCase().contains("paid") && !payStatus.toLowerCase().contains("unpaid")
                && !payStatus.toLowerCase().contains("pending");
        double amountPaid = paid ? grandTotal : 0.0;
        double balanceDue = Math.max(0, grandTotal - amountPaid);

        final String finalPatientName = orDash(patientName);
        final String finalDoctor = orDash(doctorName);
        final String finalToken = token;
        final String finalInvoiceNo = invoiceNo;
        final String finalTitle = "PHARMACY TAX INVOICE";
        final String finalInvDate = orderDate;

        Flow f = new Flow((c, page, first) -> {
            drawBrandHeader(c, "Pharmacy & Pharmaceutical Services",
                    "GSTIN: " + orDash(settings.get("gst_number")), settings);
            if (first) return drawTitleBandAndInfoStart(c, finalTitle);
            c.text(M, 20, 9f, true, NAVY, orDash(settings.get("hospital_name")) + "  |  " + finalTitle + "  |  Invoice: " + finalInvoiceNo);
            return 34f;
        });

        String[][] fields = {
                {"Invoice No", finalInvoiceNo},
                {"Invoice Date", finalInvDate},
                {"Patient ID", patientIdDisplay},
                {"Patient Name", finalPatientName},
                {"Customer Mobile", walkin && notEmpty(order.getCustomerPhone()) ? order.getCustomerPhone() : "Not recorded"},
                {"Prescribing Doctor", finalDoctor},
                {"Prescription ID", rxId},
                {"Pharmacy Token", finalToken},
                {"Payment Status", payStatus},
                {"Payment Method", payMethod},
                {"Age / Gender", notEmpty(ageGender) ? ageGender : "Not recorded"}
        };
        infoCard(f, fields, 2);

        sectionTitle(f, "Medicine Details");
        String[] headers = {"Medicine Name", "Generic Name", "Batch No.", "Expiry", "Qty", "Unit Price", "Tax", "Amount"};
        float[] widths = {120f, 92f, 58f, 52f, 28f, 58f, 42f, 73f};

        List<TableRow> rows = new ArrayList<>();
        MedicineDAO medicineDAO = new MedicineDAO();
        if (items != null) {
            for (PharmacyOrderItem it : items) {
                String medName = firstNonEmpty(it.getMedicineName(), "-");
                if ("Prescribed Medication".equalsIgnoreCase(medName) || "Medicine".equalsIgnoreCase(medName)) {
                    medName = "Item name not recorded";
                }
                Medicine med = null;
                try {
                    if (notEmpty(it.getMedicineId())) med = medicineDAO.getMedicineById(it.getMedicineId());
                    if (med == null && notEmpty(it.getMedicineName())) med = medicineDAO.getMedicineByName(it.getMedicineName());
                } catch (Exception ignored) {}
                String generic = med != null && notEmpty(med.getGenericName()) ? med.getGenericName() : "-";
                String batch = med != null && notEmpty(med.getBatchNumber()) ? med.getBatchNumber() : "-";
                String expiry = med != null && notEmpty(med.getExpiryDate()) ? med.getExpiryDate() : "-";
                String tax = (med != null && med.getGstPercentage() > 0)
                        ? trimNum(med.getGstPercentage()) + "%" : "-";
                double sub = it.getSubtotal() > 0 ? it.getSubtotal() : it.getUnitPrice() * it.getQuantity();
                rows.add(new TableRow(new String[]{
                        medName,
                        generic,
                        batch,
                        expiry,
                        String.valueOf(it.getQuantity()),
                        "Rs. " + money(it.getUnitPrice()),
                        tax,
                        "Rs. " + money(sub)
                }));
            }
        }
        if (rows.isEmpty()) {
            rows.add(new TableRow(new String[]{"No medicine items recorded for this invoice", "-", "-", "-", "-", "-", "-", "-"}));
        }
        renderTable(f, headers, widths, rows);

        // Billing summary box (right aligned)
        f.ensure(122);
        f.y += 6;
        float boxW = 225f, boxX = M + CW - boxW;
        int lineCount = 6;
        float boxH = lineCount * 14f + 16f;
        f.c.fillRect(boxX, f.y, boxW, boxH, SOFT);
        f.c.strokeRect(boxX, f.y, boxW, boxH, 0.6f, LINE);
        float ly = f.y + 15;
        summaryRow(f, boxX, boxW, ly, "Subtotal", "Rs. " + money(subtotal)); ly += 14;
        summaryRow(f, boxX, boxW, ly, "CGST", "Rs. " + money(cgst)); ly += 14;
        summaryRow(f, boxX, boxW, ly, "SGST", "Rs. " + money(sgst)); ly += 14;
        // grand total highlight band
        f.c.fillRect(boxX, ly - 11, boxW, 18, NAVY);
        f.c.text(boxX + 8, ly + 2, 8.5f, true, WHITE, "Grand Total");
        f.c.textRight(boxX + boxW - 8, ly + 2, 8.5f, true, WHITE, "Rs. " + money(grandTotal));
        ly += 20;
        summaryRow(f, boxX, boxW, ly, "Amount Paid", "Rs. " + money(amountPaid)); ly += 14;
        summaryRow(f, boxX, boxW, ly, "Balance Due", "Rs. " + money(balanceDue));
        f.y += boxH + 10;

        sectionTitle(f, "Payment Details");
        String[][] payFields = {
                {"Payment Status", payStatus},
                {"Payment Method", payMethod},
                {"Transaction Reference", txnId},
                {"Order / Dispensing Status", orDash(order.getOrderStatus())}
        };
        infoCard(f, payFields, 2);

        String pharmacist = findPharmacistName();
        sectionTitle(f, "Dispensing & Verification");
        String[][] dispFields = {
                {"Dispensed By", "Pharmacy Department"},
                {"Pharmacist", orDash(pharmacist)},
                {"Invoice Status", payStatus + (notEmpty(order.getOrderStatus()) ? " / " + order.getOrderStatus() : "")},
                {"Dispensed On", notEmpty(order.getOrderDate()) ? order.getOrderDate() : "Not recorded"}
        };
        infoCard(f, dispFields, 2);

        String policy = firstNonEmpty(settings.get("return_policy"), settings.get("pharmacy_policy"),
                settings.get("exchange_policy"));
        if (notEmpty(policy)) {
            sectionTitle(f, "Return & Exchange Policy");
            paragraph(f, policy, 8f, INK, false);
        }

        f.ensure(46);
        f.y += 10;
        f.c.line(M, f.y, M + 200, f.y, 0.8f, NAVY);
        f.c.text(M, f.y + 12, 7.5f, true, NAVY, "Authorised Signatory");
        f.c.text(M, f.y + 22, 7f, false, MUTED, "Pharmacy Manager / Registered Pharmacist");
        f.c.textRight(M + CW, f.y + 12, 7.5f, true, NAVY, orDash(firstNonEmpty(settings.get("hospital_name"), "Niramaya Hospitals")));
        f.c.textRight(M + CW, f.y + 22, 7f, false, MUTED, "Computer-generated tax invoice");
        f.y += 34;
        return finish(f, settings);
    }

    // ---- Doctor's prescription -------------------------------------------
    private static byte[] renderPrescription(Prescription rx) {
        Map<String, String> settings = safeSettings();

        Patient patient = null;
        try {
            if (notEmpty(rx.getPatientId())) patient = new PatientDAO().getPatientById(rx.getPatientId());
        } catch (Exception ignored) {}
        Doctor doctor = null;
        try {
            if (notEmpty(rx.getDoctorId())) doctor = new DoctorDAO().getDoctorById(rx.getDoctorId());
        } catch (Exception ignored) {}

        String doctorName = firstNonEmpty(rx.getDoctorName(), doctor != null ? doctor.getName() : null);
        if (doctorName != null && doctorName.toUpperCase().startsWith("DR.")) doctorName = doctorName;
        String doctorDept = firstNonEmpty(rx.getDoctorDept(), doctor != null ? doctor.getCategory() : null);
        String qualification = doctor != null ? doctor.getQualification() : null;
        String regNo = null;
        try {
            StaffDAO staffDAO = new StaffDAO();
            Staff staff = null;
            if (doctor != null && notEmpty(doctor.getEmail())) staff = staffDAO.getStaffByEmail(doctor.getEmail());
            if (staff == null && notEmpty(rx.getDoctorId())) staff = staffDAO.getStaffByEmail(rx.getDoctorId());
            if (staff == null && notEmpty(doctorName)) {
                for (Staff s : staffDAO.getAllStaff()) {
                    if (s.getFullName() != null && s.getFullName().equalsIgnoreCase(doctorName)
                            && notEmpty(s.getMedicalRegNo())) { staff = s; break; }
                }
            }
            if (staff != null && notEmpty(staff.getMedicalRegNo())) regNo = staff.getMedicalRegNo();
        } catch (Exception ignored) {}

        String patientName = firstNonEmpty(rx.getPatientName(), patient != null ? patient.getName() : null);
        String age = firstNonEmpty(rx.getPatientAge(), patient != null && patient.getAge() > 0 ? String.valueOf(patient.getAge()) : null);
        String gender = firstNonEmpty(rx.getPatientGender(), patient != null ? patient.getGender() : null);
        String blood = firstNonEmpty(rx.getBloodGroup(), patient != null ? patient.getBloodGroup() : null);

        final String fDoctorName = orDash(doctorName);
        final String fDoctorDept = orDash(doctorDept);
        final String fQualification = notEmpty(qualification) ? qualification : "";
        final String fRegNo = notEmpty(regNo) ? regNo : "";
        final String fRxId = orDash(rx.getPrescriptionId());
        final String fDate = orDash(rx.getCreatedDate());
        final String title = "PRESCRIPTION";

        Flow f = new Flow((c, page, first) -> {
            drawPrescriptionHeader(c, settings, fDoctorName, fQualification, fDoctorDept, fRegNo);
            if (first) return drawTitleBandAndInfoStart(c, title);
            c.text(M, 20, 9f, true, NAVY, orDash(settings.get("hospital_name")) + "  |  PRESCRIPTION  |  " + fRxId);
            return 34f;
        });

        String[][] info = {
                {"Prescription ID", fRxId},
                {"Prescription Date", fDate},
                {"Patient Name", orDash(patientName)},
                {"Patient ID", orDash(rx.getPatientId())},
                {"Age / Gender", (notEmpty(age) ? age : "-") + " / " + (notEmpty(gender) ? gender : "-")},
                {"Blood Group", notEmpty(blood) ? blood : "Not recorded"}
        };
        infoCard(f, info, 2);

        sectionTitle(f, "Clinical Details");
        keyValueBlock(f, "Diagnosis", notEmpty(rx.getDiagnosis()) ? rx.getDiagnosis() : "Not recorded");
        if (notEmpty(rx.getDoctorNotes())) {
            keyValueBlock(f, "Clinical Notes / Doctor's Remarks", rx.getDoctorNotes());
        }
        if (notEmpty(rx.getFollowUp())) {
            keyValueBlock(f, "Follow-up Date", rx.getFollowUp());
        }
        f.y += 4;

        sectionTitle(f, "Prescribed Medication");
        String[] headers = {"Medicine Name", "Dosage", "Morning", "Afternoon", "Night", "Timing", "Duration"};
        float[] widths = {150f, 66f, 46f, 52f, 40f, 100f, 69f};

        List<TableRow> rows = new ArrayList<>();
        List<Med> meds = parseMeds(rx.getMedicines());
        if (!meds.isEmpty()) {
            for (Med md : meds) {
                String medCell = md.name;
                if (notEmpty(md.generic) && !md.generic.equalsIgnoreCase(md.name)) {
                    medCell = md.name + "\n(" + md.generic + ")";
                }
                rows.add(new TableRow(new String[]{
                        medCell,
                        notEmpty(md.dosage) ? md.dosage : "-",
                        notEmpty(md.morning) ? md.morning : "-",
                        notEmpty(md.afternoon) ? md.afternoon : "-",
                        notEmpty(md.night) ? md.night : "-",
                        notEmpty(md.timing) ? md.timing : "-",
                        notEmpty(md.duration) ? md.duration : "-"
                }));
            }
        } else {
            rows.add(new TableRow(new String[]{"No medicines recorded on this prescription", "-", "-", "-", "-", "-", "-"}));
        }
        renderTable(f, headers, widths, rows);

        // Signature / verification
        f.ensure(72);
        f.y += 14;
        float sigX = M + CW - 200;
        f.c.line(sigX, f.y + 26, M + CW, f.y + 26, 0.8f, NAVY);
        f.c.text(sigX, f.y + 38, 9f, true, NAVY, fit(fDoctorName, 200, 9f, true));
        String sub = fDoctorDept;
        if (notEmpty(fQualification)) sub = fQualification + (notEmpty(fDoctorDept) ? ", " + fDoctorDept : "");
        f.c.text(sigX, f.y + 49, 7f, false, MUTED, fit(sub, 200, 7f, false));
        f.c.text(sigX, f.y + 58, 7f, false, MUTED, "Authorised Medical Practitioner");
        f.c.text(M, f.y + 38, 7.5f, true, TEAL, "Electronically generated");
        f.c.text(M, f.y + 49, 7f, false, MUTED, "Niramaya Smart Hospital Management System");
        f.y += 72;

        return finish(f, settings);
    }

    // ---- Branding helpers ------------------------------------------------
    private static float drawTitleBandAndInfoStart(Canvas c, String title) {
        c.fillRect(M, 84, CW, 26, NAVY);
        c.fillRect(M, 110, CW, 2.5f, TEAL);
        c.textCenter(M + CW / 2f, 101, 12f, true, WHITE, title);
        return 128f;
    }

    private static void drawBrandHeader(Canvas c, String deptLine1, String deptLine2, Map<String, String> s) {
        // Medical cross logo
        c.fillRect(36, 42, 28, 10, TEAL);
        c.fillRect(45, 33, 10, 28, TEAL);
        c.fillRect(40, 44, 20, 6, TEAL_L);

        String hospitalName = s.get("hospital_name") != null ? s.get("hospital_name") : "NIRAMAYA HOSPITALS";
        c.text(74, 43, 15f, true, NAVY, hospitalName.toUpperCase());
        c.text(74, 55, 6.8f, true, TEAL, "Healing Today. Healthier Tomorrow.");

        c.line(274, 31, 274, 66, 0.7f, LINE);

        c.text(286, 38, 9.5f, true, NAVY, deptLine1);
        if (notEmpty(deptLine2)) c.text(286, 50, 7f, false, MUTED, fit(deptLine2, 240, 7f, false));
        String contact = "";
        if (notEmpty(s.get("phone"))) contact += s.get("phone");
        if (notEmpty(s.get("email"))) contact += (contact.isEmpty() ? "" : "  |  ") + s.get("email");
        if (notEmpty(contact)) c.text(286, 62, 7f, false, MUTED, fit(contact, 245, 7f, false));

        c.fillRect(M, 74, CW, 1.4f, NAVY);
        c.fillRect(M, 75.8f, CW, 0.8f, TEAL);
    }

    private static void drawPrescriptionHeader(Canvas c, Map<String, String> s, String doctorName,
                                               String qualification, String dept, String regNo) {
        c.fillRect(36, 42, 28, 10, TEAL);
        c.fillRect(45, 33, 10, 28, TEAL);
        c.fillRect(40, 44, 20, 6, TEAL_L);
        String hospitalName = s.get("hospital_name") != null ? s.get("hospital_name") : "NIRAMAYA HOSPITALS";
        c.text(74, 43, 15f, true, NAVY, hospitalName.toUpperCase());
        c.text(74, 55, 6.8f, true, TEAL, "Healing Today. Healthier Tomorrow.");

        c.line(274, 31, 274, 66, 0.7f, LINE);

        c.text(286, 37, 9.5f, true, NAVY, fit(doctorName, 245, 9.5f, true));
        String q = qualification;
        if (notEmpty(q) && notEmpty(dept)) q = q + "  |  " + dept;
        else if (notEmpty(dept)) q = dept;
        if (notEmpty(q)) c.text(286, 48, 7f, false, MUTED, fit(q, 245, 7f, false));
        if (notEmpty(regNo)) c.text(286, 58, 7f, false, MUTED, "Reg. No. : " + regNo);
        String contact = "";
        if (notEmpty(s.get("phone"))) contact += s.get("phone");
        if (notEmpty(s.get("email"))) contact += (contact.isEmpty() ? "" : "  |  ") + s.get("email");
        if (notEmpty(contact)) c.text(286, 67, 7f, false, MUTED, fit(contact, 245, 7f, false));

        c.fillRect(M, 76, CW, 1.4f, NAVY);
        c.fillRect(M, 77.8f, CW, 0.8f, TEAL);
    }

    private static void drawFooter(Canvas c, int page, int total, Map<String, String> s) {
        c.text(M, 796, 6.5f, false, MUTED, "Computer-generated document - Niramaya Smart Hospital Management System");
        c.fillRect(0, 803, PW, 3, TEAL);
        c.fillRect(0, 806, PW, 36, NAVY);
        String addr = notEmpty(s.get("address")) ? s.get("address") : "";
        String phone = notEmpty(s.get("phone")) ? s.get("phone") : "";
        String email = notEmpty(s.get("email")) ? s.get("email") : "";
        c.text(M, 823, 7f, false, WHITE, fit(addr, 330, 7f, false));
        c.text(M, 833, 7f, false, WHITE, "www.niramaya.health");
        c.textRight(PW - M, 823, 7f, false, WHITE, fit(phone + (email.isEmpty() ? "" : "  |  " + email), 250, 7f, false));
        c.textRight(PW - M, 833, 7f, false, WHITE, "Page " + page + " of " + total);
    }

    // ---- Layout helpers ---------------------------------------------------
    private static void infoCard(Flow f, String[][] fields, int cols) {
        int rows = (fields.length + cols - 1) / cols;
        float h = rows * 15f + 10f;
        f.ensure(h + 10f);
        float x = M, w = CW;
        f.c.fillRect(x, f.y, w, h, SOFT);
        f.c.strokeRect(x, f.y, w, h, 0.6f, LINE);
        float colW = w / cols;
        for (int i = 0; i < fields.length; i++) {
            int r = i / cols, cIdx = i % cols;
            float fx = x + 9 + cIdx * colW;
            float fy = f.y + 15 + r * 15f;
            String label = fields[i][0] + " : ";
            f.c.text(fx, fy, 7.2f, true, MUTED, label);
            float lw = textWidth(label, 7.2f, true);
            float maxValW = colW - 16 - lw;
            f.c.text(fx + lw, fy, 8.3f, true, NAVY, fit(orDash(fields[i][1]), maxValW, 8.3f, true));
        }
        f.y += h + 10f;
    }

    private static void sectionTitle(Flow f, String title) {
        f.ensure(30);
        f.c.fillRect(M, f.y, 3, 12, TEAL);
        f.c.text(M + 9, f.y + 10, 9.5f, true, NAVY, title.toUpperCase());
        f.c.line(M, f.y + 16, M + CW, f.y + 16, 0.8f, LINE);
        f.y += 26;
    }

    private static void keyValueBlock(Flow f, String label, String value) {
        f.ensure(16);
        f.c.text(M, f.y + 9, 8f, true, NAVY, label + " : ");
        float lw = textWidth(label + " : ", 8f, true);
        List<String> lines = wrap(orDash(value), CW - lw, 8.3f, false);
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) { f.ensure(11); }
            f.c.text(i == 0 ? M + lw : M, f.y + 9, 8.3f, false, INK, lines.get(i));
            f.y += 11;
        }
        f.y += 3;
    }

    private static void paragraph(Flow f, String text, float size, float[] color, boolean bold) {
        for (String line : wrap(orDash(text), CW, size, bold)) {
            f.ensure(11);
            f.c.text(M, f.y + 9, size, bold, color, line);
            f.y += 11;
        }
    }

    private static void summaryRow(Flow f, float x, float w, float y, String label, String value) {
        f.c.text(x + 8, y, 8f, false, MUTED, label);
        f.c.textRight(x + w - 8, y, 8f, true, INK, value);
    }

    // ---- Table rendering with automatic pagination + repeated header ------
    static class TableRow {
        final String[] cells;
        boolean section;
        TableRow(String[] cells) { this.cells = cells; this.section = false; }
        static TableRow section(String title) {
            TableRow r = new TableRow(new String[]{title});
            r.section = true;
            return r;
        }
    }

    private static void renderTable(Flow f, String[] headers, float[] widths, List<TableRow> rows) {
        float totalW = 0;
        for (float w : widths) totalW += w;
        drawTableHeader(f, headers, widths, totalW);
        boolean alt = false;
        for (TableRow row : rows) {
            if (row.section) {
                f.ensure(19);
                f.c.fillRect(M, f.y, totalW, 16, SOFTBLUE);
                f.c.text(M + 6, f.y + 11, 7.3f, true, NAVY, fit(orDash(row.cells[0]).toUpperCase(), totalW - 12, 7.3f, true));
                f.y += 16;
                alt = false;
                continue;
            }
            // Wrap each cell and compute row height.
            List<List<String>> cellLines = new ArrayList<>();
            int maxLines = 1;
            for (int i = 0; i < widths.length; i++) {
                String txt = i < row.cells.length ? orDash(row.cells[i]) : "-";
                List<String> lines = wrap(txt, widths[i] - 8, 7.3f, false);
                if (lines.isEmpty()) lines.add("");
                cellLines.add(lines);
                if (lines.size() > maxLines) maxLines = lines.size();
            }
            float rowH = maxLines * 9.6f + 7f;
            if (f.y + rowH > f.bottom) {
                f.newPage();
                drawTableHeader(f, headers, widths, totalW);
                alt = false;
            }
            if (alt) f.c.fillRect(M, f.y, totalW, rowH, SOFT);
            f.c.line(M, f.y + rowH, M + totalW, f.y + rowH, 0.5f, LINE);
            float cx = M;
            for (int i = 0; i < widths.length; i++) {
                List<String> lines = cellLines.get(i);
                boolean center = widths[i] <= 52f;
                boolean right = i == widths.length - 1 && widths.length == 8; // Amount column
                float ty = f.y + 11;
                for (String line : lines) {
                    String val = line;
                    float[] col = INK;
                    boolean bold = false;
                    String low = val.trim().toLowerCase();
                    if (low.equals("normal")) { col = GREEN; bold = true; }
                    else if (low.equals("high") || low.equals("low") || low.equals("abnormal")) { col = RED; bold = true; }
                    if (center) f.c.textCenter(cx + widths[i] / 2f, ty, 7.3f, bold, col, val);
                    else if (right) f.c.textRight(cx + widths[i] - 4, ty, 7.3f, bold, col, val);
                    else f.c.text(cx + 4, ty, 7.3f, bold, col, val);
                    ty += 9.6f;
                }
                cx += widths[i];
            }
            f.y += rowH;
            alt = !alt;
        }
        f.y += 8;
    }

    private static void drawTableHeader(Flow f, String[] headers, float[] widths, float totalW) {
        f.ensure(24);
        f.c.fillRect(M, f.y, totalW, 19, NAVY);
        float cx = M;
        for (int i = 0; i < widths.length; i++) {
            boolean center = widths[i] <= 52f;
            boolean right = i == widths.length - 1 && widths.length == 8;
            String h = i < headers.length ? headers[i] : "";
            if (center) f.c.textCenter(cx + widths[i] / 2f, f.y + 12.5f, 7f, true, WHITE, fit(h, widths[i] - 4, 7f, true));
            else if (right) f.c.textRight(cx + widths[i] - 4, f.y + 12.5f, 7f, true, WHITE, fit(h, widths[i] - 4, 7f, true));
            else f.c.text(cx + 4, f.y + 12.5f, 7f, true, WHITE, fit(h, widths[i] - 8, 7f, true));
            cx += widths[i];
        }
        f.y += 19;
    }

    // ---- Flow / pagination -----------------------------------------------
    interface PageHeader {
        float draw(Canvas c, int page, boolean first);
    }

    static class Flow {
        final Canvas c = new Canvas();
        final PageHeader header;
        int page = 0;
        float y;
        final float bottom = 782f;
        Flow(PageHeader h) { this.header = h; newPage(); }
        void newPage() { c.newPage(); page++; y = header.draw(c, page, page == 1); }
        void ensure(float h) { if (y + h > bottom) newPage(); }
    }

    private static byte[] finish(Flow f, Map<String, String> settings) {
        int total = f.c.pages.size();
        for (int i = 0; i < total; i++) {
            f.c.setPage(i);
            drawFooter(f.c, i + 1, total, settings);
        }
        return f.c.toBytes();
    }

    // ---- Minimal multi-page PDF canvas -----------------------------------
    static class Canvas {
        final List<StringBuilder> pages = new ArrayList<>();
        StringBuilder cur;
        void newPage() { cur = new StringBuilder(); pages.add(cur); }
        void setPage(int i) { cur = pages.get(i); }
        private String col(float[] c) { return num(c[0]) + " " + num(c[1]) + " " + num(c[2]); }
        private static String num(float v) { return String.format(Locale.US, "%.3f", v); }
        private static String nn(float v) { return String.format(Locale.US, "%.2f", v); }

        void fillRect(float x, float y, float w, float h, float[] c) {
            cur.append(col(c)).append(" rg\n").append(nn(x)).append(' ').append(nn(PH - y - h))
               .append(' ').append(nn(w)).append(' ').append(nn(h)).append(" re f\n");
        }
        void strokeRect(float x, float y, float w, float h, float lw, float[] c) {
            cur.append(col(c)).append(" RG\n").append(nn(lw)).append(" w\n")
               .append(nn(x)).append(' ').append(nn(PH - y - h)).append(' ')
               .append(nn(w)).append(' ').append(nn(h)).append(" re S\n");
        }
        void line(float x1, float y1, float x2, float y2, float lw, float[] c) {
            cur.append(col(c)).append(" RG\n").append(nn(lw)).append(" w\n")
               .append(nn(x1)).append(' ').append(nn(PH - y1)).append(" m\n")
               .append(nn(x2)).append(' ').append(nn(PH - y2)).append(" l S\n");
        }
        void text(float x, float y, float size, boolean bold, float[] c, String s) {
            if (s == null || s.isEmpty()) return;
            cur.append("BT /").append(bold ? "F2" : "F1").append(' ').append(nn(size)).append(" Tf ")
               .append(col(c)).append(" rg 1 0 0 1 ").append(nn(x)).append(' ').append(nn(PH - y))
               .append(" Tm (").append(pdfText(s)).append(") Tj ET\n");
        }
        void textRight(float xRight, float y, float size, boolean bold, float[] c, String s) {
            if (s == null || s.isEmpty()) return;
            text(xRight - textWidth(s, size, bold), y, size, bold, c, s);
        }
        void textCenter(float cx, float y, float size, boolean bold, float[] c, String s) {
            if (s == null || s.isEmpty()) return;
            text(cx - textWidth(s, size, bold) / 2f, y, size, bold, c, s);
        }

        byte[] toBytes() {
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write("%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII));
                out.write("%\u00E2\u00E3\u00CF\u00D3\n".getBytes(StandardCharsets.ISO_8859_1));
                List<Integer> offsets = new ArrayList<>();
                int n = pages.size();
                // object 1 = catalog, 2 = pages, 3 = F1, 4 = F2, then pages
                writeObj(out, offsets, 1, "<< /Type /Catalog /Pages 2 0 R >>");
                StringBuilder kids = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    if (i > 0) kids.append(' ');
                    kids.append(5 + i * 2).append(" 0 R");
                }
                writeObj(out, offsets, 2, "<< /Type /Pages /Kids [" + kids + "] /Count " + n + " >>");
                writeObj(out, offsets, 3, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>");
                writeObj(out, offsets, 4, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>");
                for (int i = 0; i < n; i++) {
                    int pageId = 5 + i * 2, contentId = pageId + 1;
                    writeObj(out, offsets, pageId,
                            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + (int) PW + " " + (int) PH
                            + "] /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents " + contentId + " 0 R >>");
                    byte[] stream = pages.get(i).toString().getBytes(StandardCharsets.ISO_8859_1);
                    // streaming object so we keep the byte length exact
                    offsets.add(out.size());
                    out.write((contentId + " 0 obj\n<< /Length " + stream.length + " >>\nstream\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(stream);
                    out.write("\nendstream\nendobj\n".getBytes(StandardCharsets.US_ASCII));
                }
                int xrefPos = out.size();
                int size = 5 + n * 2;
                out.write(("xref\n0 " + size + "\n").getBytes(StandardCharsets.US_ASCII));
                out.write("0000000000 65535 f \n".getBytes(StandardCharsets.US_ASCII));
                for (Integer off : offsets) {
                    out.write(String.format(Locale.US, "%010d 00000 n \n", off).getBytes(StandardCharsets.US_ASCII));
                }
                out.write(("trailer\n<< /Size " + size + " /Root 1 0 R >>\nstartxref\n" + xrefPos + "\n%%EOF\n")
                        .getBytes(StandardCharsets.US_ASCII));
                return out.toByteArray();
            } catch (Exception e) {
                System.err.println("[HospitalDocuments] PDF assembly error: " + e.getMessage());
                return new byte[0];
            }
        }

        private static void writeObj(ByteArrayOutputStream out, List<Integer> offsets, int id, String body) throws Exception {
            offsets.add(out.size());
            out.write((id + " 0 obj\n" + body + "\nendobj\n").getBytes(StandardCharsets.US_ASCII));
        }
    }

    // ---- Text helpers -----------------------------------------------------
    static String pdfText(String s) {
        if (s == null) return "";
        s = s.replace("\u20B9", "Rs.").replace("\u2013", "-").replace("\u2014", "-")
             .replace("\u2018", "'").replace("\u2019", "'").replace("\u201C", "\"").replace("\u201D", "\"")
             .replace("\u2026", "...").replace("\r", " ").replace("\n", " ");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' || ch == '(' || ch == ')') b.append('\\').append(ch);
            else if (ch >= 32 && ch <= 126) b.append(ch);
            else if (ch == '\t') b.append(' ');
            // other non-ASCII characters are dropped safely
        }
        return b.toString();
    }

    static float textWidth(String s, float size, boolean bold) {
        if (s == null || s.isEmpty()) return 0;
        float units = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ' ' || "il.,:;!'|()[]{}/-".indexOf(ch) >= 0) units += 0.28f;
            else if ("mwMW@".indexOf(ch) >= 0) units += 0.86f;
            else if (Character.isUpperCase(ch) || Character.isDigit(ch)) units += 0.58f;
            else units += 0.5f;
        }
        return units * size * (bold ? 1.04f : 1f);
    }

    static String fit(String s, float maxW, float size, boolean bold) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        if (textWidth(s, size, bold) <= maxW) return s;
        String ell = "...";
        int len = s.length();
        while (len > 1 && textWidth(s.substring(0, len) + ell, size, bold) > maxW) len--;
        return s.substring(0, len) + ell;
    }

    static List<String> wrap(String text, float maxW, float size, boolean bold) {
        List<String> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) { out.add(""); return out; }
        for (String para : text.replace("\r", "").split("\n", -1)) {
            String[] words = para.trim().split("\\s+");
            if (words.length == 1 && words[0].isEmpty()) { out.add(""); continue; }
            StringBuilder line = new StringBuilder();
            for (String word : words) {
                String test = line.length() == 0 ? word : line + " " + word;
                if (line.length() > 0 && textWidth(test, size, bold) > maxW) {
                    out.add(line.toString());
                    line.setLength(0);
                    line.append(word);
                } else {
                    line.setLength(0);
                    line.append(test);
                }
            }
            if (line.length() > 0) out.add(line.toString());
        }
        return out;
    }

    static boolean notEmpty(String s) { return s != null && !s.trim().isEmpty() && !"null".equalsIgnoreCase(s.trim()); }
    static String orDash(String s) { return notEmpty(s) ? s.trim() : "-"; }
    static String firstNonEmpty(String... vals) {
        for (String v : vals) if (notEmpty(v)) return v.trim();
        return null;
    }
    static String money(double v) {
        DecimalFormat df = new DecimalFormat("#,##,##0.00", new java.text.DecimalFormatSymbols(Locale.US));
        return df.format(v);
    }
    static String trimNum(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        return String.format(Locale.US, "%.2f", v);
    }
    private static Map<String, String> safeSettings() {
        try { return new AdminDAO().getHospitalSettings(); }
        catch (Exception e) { return new LinkedHashMap<>(); }
    }
    private static String findPharmacistName() {
        try {
            StaffDAO dao = new StaffDAO();
            for (Staff s : dao.getAllStaff()) {
                String role = s.getRole() != null ? s.getRole().toLowerCase() : "";
                if (role.contains("pharm") && notEmpty(s.getFullName())) return s.getFullName();
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ---- Prescription medicine parsing -----------------------------------
    static class Med {
        String name = "", generic = "", dosage = "", morning = "", afternoon = "", night = "", timing = "", duration = "";
    }

    private static final Pattern KV_PATTERN = Pattern.compile(
            "\"([^\"]+)\"\\s*:\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|(-?[0-9.]+))");

    static List<Med> parseMeds(String raw) {
        List<Med> out = new ArrayList<>();
        if (!notEmpty(raw)) return out;
        String t = raw.trim();
        // Some earlier UI versions double-escaped the stored JSON ({\"name\":\"...\"}).
        t = t.replace("\\\"", "\"");
        if (t.startsWith("[")) {
            int i = 0;
            while (true) {
                int start = t.indexOf('{', i);
                if (start < 0) break;
                int end = t.indexOf('}', start);
                if (end < 0) break;
                Map<String, String> m = new LinkedHashMap<>();
                Matcher matcher = KV_PATTERN.matcher(t.substring(start, end + 1));
                while (matcher.find()) {
                    String key = matcher.group(1);
                    String val = matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
                    m.put(key.toLowerCase(Locale.ROOT), val == null ? "" : val.replace("\\\"", "\"").trim());
                }
                Med md = new Med();
                md.name = firstNonEmpty(m.get("name"), m.get("medicinename"), m.get("medicine"), m.get("drug"));
                if (md.name == null) md.name = "Medicine";
                md.generic = orEmpty(firstNonEmpty(m.get("generic"), m.get("genericname")));
                md.dosage = orEmpty(firstNonEmpty(m.get("dosage"), m.get("dose"), m.get("strength")));
                md.morning = orEmpty(firstNonEmpty(m.get("morning"), m.get("m")));
                md.afternoon = orEmpty(firstNonEmpty(m.get("afternoon"), m.get("a")));
                md.night = orEmpty(firstNonEmpty(m.get("night"), m.get("n")));
                if (md.dosage.isEmpty() && (!md.morning.isEmpty() || !md.afternoon.isEmpty() || !md.night.isEmpty())) {
                    md.dosage = (md.morning.isEmpty() ? "0" : md.morning) + "-"
                            + (md.afternoon.isEmpty() ? "0" : md.afternoon) + "-"
                            + (md.night.isEmpty() ? "0" : md.night);
                }
                md.timing = orEmpty(firstNonEmpty(m.get("timing"), m.get("instructions"), m.get("food"), m.get("administration")));
                String dur = firstNonEmpty(m.get("days"), m.get("duration"));
                md.duration = orEmpty(dur);
                if (md.duration.matches("\\d+")) md.duration = md.duration + " Days";
                out.add(md);
                i = end + 1;
            }
            if (!out.isEmpty()) return out;
        }
        // Legacy plain list (comma / semicolon / newline separated names only)
        String[] parts = t.split("[,;\\n]");
        for (String p : parts) {
            String name = p.trim();
            if (name.isEmpty()) continue;
            Med md = new Med();
            md.name = name;
            out.add(md);
        }
        return out;
    }

    private static String orEmpty(String s) { return s == null ? "" : s.trim(); }
}
