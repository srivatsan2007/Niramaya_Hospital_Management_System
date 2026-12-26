package com.hospital.service;

import com.hospital.model.LabReport;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Service to generate professional hospital PDF & HTML laboratory reports for Niramaya Hospitals.
 * Automatically saves files to `Reports/` and `public/Reports/`.
 */
public class PDFGenerator {

    public static File generateReportPDF(LabReport report, String parametersHtmlTable) {
        try {
            File reportsDir = new File("Reports");
            if (!reportsDir.exists()) reportsDir.mkdirs();
            File publicReportsDir = new File("public/Reports");
            if (!publicReportsDir.exists()) publicReportsDir.mkdirs();

            String pid = report.getPatientId() != null ? report.getPatientId() : "NA";
            String rid = report.getReportId() != null ? report.getReportId() : "REPORT";
            String filename = "LabReport_" + pid + "_" + rid + ".pdf";
            File targetFile = new File(reportsDir, filename);
            File publicTargetFile = new File(publicReportsDir, filename);

            byte[] bytes = HospitalDocuments.labReportPdf(report);
            if (bytes.length == 0) {
                System.err.println("Could not build lab report PDF for " + rid);
                return null;
            }
            saveBinaryFile(targetFile, bytes);
            saveBinaryFile(publicTargetFile, bytes);
            System.out.println("Generated Lab Report PDF at: " + targetFile.getAbsolutePath());
            return targetFile;
        } catch (Exception e) {
            System.err.println("Error generating PDF report: " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    private static void saveHtmlFile(File file, String content) throws Exception {
        try (PrintWriter writer = new PrintWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            writer.write(content);
        }
    }

    private static void saveBinaryFile(File file, byte[] data) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
        }
    }

    public static String buildReportHTML(LabReport report, String parametersTable) {
        LabReportTemplates.Profile prof = LabReportTemplates.resolve(report.getTestName());
        String accent = prof.accent;
        String pId = report.getPatientId();
        String rId = report.getReportId();
        String bId = report.getBookingId();
        String qrData = "NIRAMAYA-LAB-REPORT|ReportID:" + rId + "|PatientID:" + pId + "|BookingID:" + bId;

        String patName = report.getPatientName();
        if (patName == null || patName.trim().isEmpty() || "Patient".equalsIgnoreCase(patName.trim()) || patName.contains("Specialist")) {
            if (report.getPatientId() != null && !report.getPatientId().isEmpty()) {
                try {
                    com.hospital.model.Patient pt = new com.hospital.dao.PatientDAO().getPatientById(report.getPatientId());
                    if (pt != null && pt.getName() != null && !pt.getName().isEmpty()) {
                        patName = pt.getName();
                    }
                } catch (Exception ignored) {}
            }
        }
        if (patName == null || patName.isEmpty() || patName.contains("Specialist")) patName = "Not recorded";

        String obs = report.getObservation() != null && !report.getObservation().isEmpty() ? report.getObservation() : "";
        String rem = report.getRemarks() != null && !report.getRemarks().isEmpty() ? report.getRemarks() : "";
        String table = parametersTable != null && !parametersTable.isEmpty() ? parametersTable : buildDynamicTable(report);
        String h = LabReportTemplates.esc(prof.title);

        return "<!DOCTYPE html>\n" +
               "<html lang=\"en\">\n" +
               "<head>\n" +
               "  <meta charset=\"UTF-8\">\n" +
               "  <title>" + h + " — " + rId + "</title>\n" +
               "  <style>\n" +
               "    :root { --accent: " + accent + "; }\n" +
               "    @media print { body { padding: 0; background: #fff; } .no-print { display: none !important; } .report-box { border: none !important; box-shadow: none !important; padding: 0 !important; } }\n" +
               "    body { font-family: 'Helvetica Neue', Arial, sans-serif; color: #0F2A4A; background: #F8FAFC; margin: 0; padding: 20px; }\n" +
               "    .report-box { max-width: 800px; margin: 0 auto; background: #ffffff; border: 1.5px solid #CBD5E1; border-top: 6px solid var(--accent); border-radius: 16px; padding: 36px; box-shadow: 0 10px 30px rgba(0,0,0,0.06); }\n" +
               "    .header-table { width: 100%; border-bottom: 2px solid var(--accent); padding-bottom: 16px; margin-bottom: 24px; }\n" +
               "    .brand-title { font-size: 26px; font-weight: 800; color: #06306B; margin: 0; letter-spacing: -0.5px; }\n" +
               "    .brand-sub { font-size: 13px; color: #0AB2A7; font-weight: 700; letter-spacing: 2px; text-transform: uppercase; margin-top: 4px; }\n" +
               "    .patient-card { background: #F1F5F9; border-radius: 12px; padding: 18px; margin-bottom: 24px; display: grid; grid-template-columns: 1fr 1fr; gap: 12px; font-size: 14px; }\n" +
               "    .test-badge { background: var(--accent); color: #ffffff; display: inline-block; padding: 6px 16px; border-radius: 20px; font-weight: 700; font-size: 14px; margin-bottom: 18px; }\n" +
               "    table.results-table { width: 100%; border-collapse: collapse; margin-bottom: 24px; font-size: 14px; }\n" +
               "    table.results-table th { background: #06306B; color: #ffffff; text-align: left; padding: 10px 14px; font-size: 13px; font-weight: 700; text-transform: uppercase; }\n" +
               "    table.results-table td { padding: 12px 14px; border-bottom: 1px solid #E2E8F0; }\n" +
               "    table.results-table tr.sec td { background: #EEF2F7; color: var(--accent); font-weight: 800; font-size: 12px; letter-spacing: 0.6px; text-transform: uppercase; padding: 8px 14px; }\n" +
               "    .section-title { font-size: 15px; font-weight: 700; color: #06306B; margin-top: 18px; margin-bottom: 8px; border-left: 4px solid var(--accent); padding-left: 10px; text-transform: uppercase; }\n" +
               "    .notes-box { background: #FAF5FF; border: 1px solid #E9D5FF; border-radius: 10px; padding: 14px; font-size: 13px; color: #581C87; margin-bottom: 24px; }\n" +
               "    .signatures-row { display: flex; justify-content: space-between; align-items: flex-end; margin-top: 36px; border-top: 1px solid #E2E8F0; padding-top: 20px; }\n" +
               "    .sig-block { text-align: center; width: 200px; }\n" +
               "    .sig-line { border-bottom: 1.5px solid #0F2A4A; margin-bottom: 6px; height: 40px; display: flex; align-items: flex-end; justify-content: center; font-style: italic; font-weight: 700; color: var(--accent); }\n" +
               "    .footer-note { text-align: center; font-size: 11px; color: #64748B; margin-top: 28px; border-top: 1px dashed #CBD5E1; padding-top: 12px; }\n" +
               "  </style>\n" +
               "</head>\n" +
               "<body>\n" +
               "  <div class=\"no-print\" style=\"max-width:800px; margin:0 auto 16px auto; display:flex; justify-content:space-between; align-items:center; background:#ffffff; padding:12px 20px; border-radius:12px; border:1px solid #CBD5E1;\">\n" +
               "    <div style=\"font-weight:700; color:#06306B;\">📄 Niramaya Hospitals — " + h + " (" + rId + ")</div>\n" +
               "    <button onclick=\"window.print()\" style=\"background:#0D6EFD; color:#ffffff; border:none; padding:8px 18px; border-radius:8px; font-weight:700; cursor:pointer; font-size:13px;\">🖨️ Save as PDF / Print</button>\n" +
               "  </div>\n" +
               "  <div class=\"report-box\">\n" +
               "    <table class=\"header-table\">\n" +
               "      <tr>\n" +
               "        <td>\n" +
               "          <div class=\"brand-title\">🏥 NIRAMAYA HOSPITALS</div>\n" +
               "          <div class=\"brand-sub\">Compassion. Care. Cure.</div>\n" +
               "          <div style=\"font-size: 12px; color: #64748B; margin-top: 6px;\">Department of " + LabReportTemplates.esc(prof.labSection) + "</div>\n" +
               "        </td>\n" +
               "        <td style=\"text-align: right;\">\n" +
               "          <div style=\"font-size: 14px; font-weight: 800; color: var(--accent);\">" + h + "</div>\n" +
               "          <div style=\"font-size: 12px; color: #475569;\">Report ID: <b>" + rId + "</b></div>\n" +
               "          <div style=\"font-size: 12px; color: #475569;\">Booking ID: <b>" + bId + "</b></div>\n" +
               "          <div style=\"font-size: 12px; color: #475569;\">Report Date: <b>" + report.getReportDate() + "</b></div>\n" +
               "        </td>\n" +
               "      </tr>\n" +
               "    </table>\n" +
               "\n" +
               "    <div class=\"patient-card\">\n" +
               "      <div><b>Patient Unique ID:</b> " + pId + "</div>\n" +
               "      <div><b>Recommending Doctor:</b> " + LabReportTemplates.esc(report.getDoctorName()) + "</div>\n" +
               "      <div><b>Patient Name:</b> " + LabReportTemplates.esc(patName) + "</div>\n" +
               "      <div><b>Department:</b> " + LabReportTemplates.esc(report.getDepartment()) + "</div>\n" +
               "      <div><b>Age / Gender:</b> " + report.getPatientAge() + " / " + report.getPatientGender() + "</div>\n" +
               "      <div><b>Specimen / Modality:</b> " + LabReportTemplates.esc(prof.specimen) + "</div>\n" +
               "    </div>\n" +
               "\n" +
               "    <div class=\"test-badge\">🧪 Diagnostic Test: " + LabReportTemplates.esc(report.getTestName()) + "</div>\n" +
               "\n" +
               "    " + table + "\n" +
               "\n" +
               "    <div class=\"section-title\">" + LabReportTemplates.esc(prof.interpLabel) + "</div>\n" +
               "    <div class=\"notes-box\">" + LabReportTemplates.esc(obs) + "</div>\n" +
               "\n" +
               "    <div class=\"section-title\">" + LabReportTemplates.esc(prof.remarksLabel) + "</div>\n" +
               "    <div style=\"font-size: 13px; color: #334155; margin-bottom: 24px;\">" + LabReportTemplates.esc(rem) + "</div>\n" +
               "\n" +
               "    <div class=\"signatures-row\">\n" +
               "      <div class=\"sig-block\">\n" +
               "        <div class=\"sig-line\">" + LabReportTemplates.esc(report.getUploadedBy()) + "</div>\n" +
               "        <div style=\"font-size: 11px; font-weight: 700; color: #475569;\">Technologist</div>\n" +
               "        <div style=\"font-size: 10px; color: #94A3B8;\">" + LabReportTemplates.esc(prof.labSection) + "</div>\n" +
               "      </div>\n" +
               "\n" +
               "      <div style=\"text-align: center;\">\n" +
               "        <div style=\"width: 70px; height: 70px; border: 2px dashed var(--accent); border-radius: 50%; display: flex; align-items: center; justify-content: center; font-size: 10px; font-weight: 800; color: var(--accent); margin: 0 auto 4px auto; text-align: center;\">SEAL<br>VERIFIED</div>\n" +
               "        <div style=\"font-size: 9px; color: #64748B;\">QR: " + rId + "</div>\n" +
               "      </div>\n" +
               "\n" +
               "      <div class=\"sig-block\">\n" +
               "        <div class=\"sig-line\">" + LabReportTemplates.esc(report.getVerifiedBy()) + "</div>\n" +
               "        <div style=\"font-size: 11px; font-weight: 700; color: #475569;\">" + LabReportTemplates.esc(prof.verifierRole) + "</div>\n" +
               "        <div style=\"font-size: 10px; color: #94A3B8;\">Niramaya Hospitals</div>\n" +
               "      </div>\n" +
               "    </div>\n" +
               "\n" +
               "    <div class=\"footer-note\">\n" +
               "      This report is generated electronically by Niramaya Hospitals Smart Management System.<br>\n" +
               "      Verification Code: <b>" + qrData.hashCode() + "</b> &nbsp;|&nbsp; 24/7 Diagnostics Desk: +91 44 2834 9000\n" +
               "    </div>\n" +
               "  </div>\n" +
               "</body>\n" +
               "</html>";
    }

    
    private static String escapePdf(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
                .replace("₹", "Rs.").replaceAll("[^\\x20-\\x7E]", " ");
    }

    /** Flat view of the result rows (parameter, value, reference, unit, flag) for this report's own test template. */
    public static List<String[]> extractLabTableRows(LabReport report) {
        List<String[]> rows = new ArrayList<>();
        for (LabReportTemplates.Section sec : LabReportTemplates.buildSections(report)) {
            for (LabReportTemplates.Row r : sec.rows) {
                rows.add(new String[]{r.param, r.value, r.reference, r.unit, r.flag});
            }
        }
        return rows;
    }

    /** HTML results table; the columns and groups depend on the report type (measurements vs findings). */
    public static String buildDynamicTable(LabReport report) {
        LabReportTemplates.Profile prof = LabReportTemplates.resolve(report.getTestName());
        List<LabReportTemplates.Section> sections = LabReportTemplates.buildSections(report);
        boolean findings = prof.isFindings();
        int cols = findings ? 2 : 5;
        StringBuilder sb = new StringBuilder();
        sb.append("<table class=\"results-table\">\n  <thead><tr>");
        if (findings) {
            sb.append("<th style=\"width:32%\">Finding / Parameter</th><th>Observation</th>");
        } else {
            sb.append("<th>Parameter / Investigation</th><th>Observed Result</th><th>Reference Range</th><th>Unit</th><th>Flag</th>");
        }
        sb.append("</tr></thead>\n  <tbody>\n");
        for (LabReportTemplates.Section sec : sections) {
            sb.append("    <tr class=\"sec\"><td colspan=\"").append(cols).append("\">").append(LabReportTemplates.esc(sec.title)).append("</td></tr>\n");
            for (LabReportTemplates.Row r : sec.rows) {
                sb.append("    <tr>\n      <td><b>").append(LabReportTemplates.esc(r.param)).append("</b></td>\n");
                if (findings) {
                    sb.append("      <td>").append(LabReportTemplates.esc(r.value)).append("</td>\n");
                } else {
                    boolean normal = "Normal".equalsIgnoreCase(r.flag);
                    String flagCell = r.flag == null || r.flag.isEmpty() ? "&mdash;"
                            : "<span style=\"background:" + (normal ? "#DCFCE7" : "#FEE2E2") + "; color:" + (normal ? "#16A34A" : "#DC2626")
                              + "; font-weight:700; padding:2px 8px; border-radius:12px; font-size:12px;\">" + LabReportTemplates.esc(r.flag) + "</span>";
                    boolean abnormal = !normal && r.flag != null && !r.flag.isEmpty();
                    sb.append("      <td><b style=\"color:").append(abnormal ? "#DC2626" : "#0A4DA6").append(";\">").append(LabReportTemplates.esc(r.value)).append("</b></td>\n")
                      .append("      <td>").append(LabReportTemplates.esc(r.reference.isEmpty() ? "—" : r.reference)).append("</td>\n")
                      .append("      <td>").append(LabReportTemplates.esc(r.unit.isEmpty() ? "—" : r.unit)).append("</td>\n")
                      .append("      <td>").append(flagCell).append("</td>\n");
                }
                sb.append("    </tr>\n");
            }
        }
        sb.append("  </tbody>\n</table>");
        return sb.toString();
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.1f", v);
    }

    private static String trunc(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 2)) + "..";
    }

    /** Word-wraps text to lines of at most {@code width} characters. */
    private static List<String> wrap(String text, int width) {
        List<String> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) { out.add(""); return out; }
        StringBuilder line = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            if (line.length() > 0 && line.length() + 1 + word.length() > width) {
                out.add(line.toString());
                line.setLength(0);
            }
            if (line.length() > 0) line.append(' ');
            line.append(word);
        }
        if (line.length() > 0) out.add(line.toString());
        return out;
    }

    public static byte[] generateBinaryPdf(LabReport report, List<String[]> rows) {
        return HospitalDocuments.labReportPdf(report);
    }

    public static byte[] createPharmacyInvoicePdfBytes(com.hospital.model.PharmacyOrder order, List<com.hospital.model.PharmacyOrderItem> items, String patientName, String doctorName) {
        return HospitalDocuments.pharmacyInvoicePdf(order, items, patientName, doctorName);
    }

    public static File generatePharmacyInvoicePDF(com.hospital.model.PharmacyOrder order, java.util.List<com.hospital.model.PharmacyOrderItem> items, String patientName, String doctorName) {
        try {
            if (order == null) return null;
            File reportsDir = new File("Reports");
            if (!reportsDir.exists()) reportsDir.mkdirs();
            File publicReportsDir = new File("public/Reports");
            if (!publicReportsDir.exists()) publicReportsDir.mkdirs();

            String token = order.getPharmacyToken() != null ? order.getPharmacyToken() : "NA";
            String oid = order.getOrderId() != null ? order.getOrderId() : "NA";
            String filename = "PharmacyInvoice_" + token + "_" + oid + ".pdf";
            File targetFile = new File(reportsDir, filename);
            File publicTargetFile = new File(publicReportsDir, filename);

            byte[] bytes = HospitalDocuments.pharmacyInvoicePdf(order, items, patientName, doctorName);
            if (bytes.length == 0) {
                System.err.println("Could not build pharmacy invoice PDF for " + oid);
                return null;
            }
            saveBinaryFile(targetFile, bytes);
            saveBinaryFile(publicTargetFile, bytes);
            System.out.println("Generated Pharmacy Invoice PDF at: " + targetFile.getAbsolutePath());
            return targetFile;
        } catch (Exception e) {
            System.err.println("Error generating Pharmacy Invoice PDF: " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    public static File generatePrescriptionPDF(com.hospital.model.Prescription rx) {
        try {
            if (rx == null) return null;
            File reportsDir = new File("Reports");
            if (!reportsDir.exists()) reportsDir.mkdirs();
            File publicReportsDir = new File("public/Reports");
            if (!publicReportsDir.exists()) publicReportsDir.mkdirs();

            String pid = rx.getPatientId() != null ? rx.getPatientId() : "NA";
            String rxid = rx.getPrescriptionId() != null ? rx.getPrescriptionId() : "RX";
            String filename = "Prescription_" + pid + "_" + rxid + ".pdf";
            File targetFile = new File(reportsDir, filename);
            File publicTargetFile = new File(publicReportsDir, filename);

            byte[] bytes = HospitalDocuments.prescriptionPdf(rx);
            if (bytes.length == 0) {
                System.err.println("Could not build prescription PDF for " + rxid);
                return null;
            }
            saveBinaryFile(targetFile, bytes);
            saveBinaryFile(publicTargetFile, bytes);
            System.out.println("Generated Prescription PDF at: " + targetFile.getAbsolutePath());
            return targetFile;
        } catch (Exception e) {
            System.err.println("Error generating Prescription PDF: " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }
}
