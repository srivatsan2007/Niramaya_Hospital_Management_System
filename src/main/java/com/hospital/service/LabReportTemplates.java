package com.hospital.service;

import com.hospital.model.LabReport;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-test laboratory report templates.
 *
 * Every diagnostic test (CBC, Blood Sugar, Lipid, LFT, KFT, Thyroid, Urine, X-Ray, ECG ...) has its
 * own report type: its own title, specimen, parameter groups, reference ranges and sign-off role.
 * The definitions live in public/assets/lab-test-profiles.txt, which is the same file the lab
 * dashboard uses to build the data-entry form, so the form and the generated report never drift apart.
 */
public class LabReportTemplates {

    public static class Param {
        public String name, unit, refMale, refFemale, kind, defaultValue, section;

        /** Label used on the entry form and as the key inside testDataJson, e.g. "Fasting Blood Sugar (FBS) (mg/dL)". */
        public String label() {
            return unit == null || unit.isEmpty() ? name : name + " (" + unit + ")";
        }
    }

    public static class Profile {
        public String key, title, labSection, specimen, verifierRole, layout, accent;
        public String interpLabel, remarksLabel, defaultInterp, defaultRemarks;
        public Pattern match;
        public List<Param> params = new ArrayList<>();

        public boolean isFindings() { return "FINDINGS".equalsIgnoreCase(layout); }
    }

    public static class Row {
        public String section, param, value, reference, unit, flag;
        public Row(String section, String param, String value, String reference, String unit, String flag) {
            this.section = section; this.param = param; this.value = value;
            this.reference = reference; this.unit = unit; this.flag = flag;
        }
    }

    public static class Section {
        public String title;
        public List<Row> rows = new ArrayList<>();
        public Section(String title) { this.title = title; }
    }

    private static final String PROFILE_FILE = "public/assets/lab-test-profiles.txt";
    private static List<Profile> cache = null;
    private static long cacheStamp = -1;

    // ------------------------------------------------------------------ loading

    private static synchronized List<Profile> profiles() {
        File f = new File(PROFILE_FILE);
        long stamp = f.exists() ? f.lastModified() : 0;
        if (cache == null || stamp != cacheStamp) {
            List<Profile> loaded = new ArrayList<>();
            try {
                if (f.exists()) {
                    loaded = parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                System.err.println("Could not read " + PROFILE_FILE + ": " + e.getMessage());
            }
            if (loaded.isEmpty()) loaded.add(fallbackProfile());
            cache = loaded;
            cacheStamp = stamp;
        }
        return cache;
    }

    static List<Profile> parse(String text) {
        List<Profile> out = new ArrayList<>();
        Profile cur = null;
        String section = "Test Result";
        for (String raw : text.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split("~", -1);
            if (f[0].equals("@profile") && f.length >= 13) {
                cur = new Profile();
                cur.key = f[1];
                cur.match = Pattern.compile(f[2], Pattern.CASE_INSENSITIVE);
                cur.title = f[3]; cur.labSection = f[4]; cur.specimen = f[5]; cur.verifierRole = f[6];
                cur.layout = f[7]; cur.accent = f[8]; cur.interpLabel = f[9]; cur.remarksLabel = f[10];
                cur.defaultInterp = f[11]; cur.defaultRemarks = f[12];
                out.add(cur);
            } else if (f[0].equals("@section") && f.length >= 2) {
                section = f[1];
            } else if (f[0].equals("P") && f.length >= 7 && cur != null) {
                Param p = new Param();
                p.name = f[1]; p.unit = f[2]; p.refMale = f[3]; p.refFemale = f[4];
                p.kind = f[5].isEmpty() ? "NUM" : f[5].toUpperCase();
                p.defaultValue = f[6]; p.section = section;
                cur.params.add(p);
            }
        }
        return out;
    }

    private static Profile fallbackProfile() {
        Profile p = new Profile();
        p.key = "generic"; p.title = "LABORATORY REPORT"; p.labSection = "Diagnostic Laboratory";
        p.specimen = "As per test"; p.verifierRole = "Chief Pathologist"; p.layout = "FINDINGS"; p.accent = "#0A4DA6";
        p.interpLabel = "Clinical Observations"; p.remarksLabel = "Pathologist Remarks";
        p.defaultInterp = ""; p.defaultRemarks = ""; p.match = Pattern.compile(".*");
        return p;
    }

    /** Picks the report template for a test name (first matching profile wins). */
    public static Profile resolve(String testName) {
        String t = testName == null ? "" : testName;
        for (Profile p : profiles()) {
            if (p.match.matcher(t).find()) return p;
        }
        return profiles().get(profiles().size() - 1);
    }

    // ------------------------------------------------------------------ test data

    /**
     * Parses the flat {"label":"value"} JSON the lab dashboard stores in testDataJson. Order is kept,
     * and JSON that arrives still escaped (\" instead of ") from the older API handler is tolerated.
     */
    public static Map<String, String> parseTestData(String json) {
        Map<String, String> map = new LinkedHashMap<>();
        if (json == null) return map;
        String s = json.trim().replace("\\\"", "\"").replace("\\\\", "\\");
        if (s.startsWith("{")) s = s.substring(1);
        if (s.endsWith("}")) s = s.substring(0, s.length() - 1);
        Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(s);
        while (m.find()) {
            map.put(m.group(1).trim(), m.group(2).trim());
        }
        return map;
    }

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    private static boolean isFemale(LabReport r) {
        String g = r.getPatientGender();
        return g != null && g.trim().toLowerCase().startsWith("f");
    }

    /** Builds the ordered, grouped result rows for a report using its own test template. */
    public static List<Section> buildSections(LabReport report) {
        Profile prof = resolve(report.getTestName());
        boolean female = isFemale(report);
        Map<String, String> data = parseTestData(report.getTestDataJson());
        Set<String> used = new HashSet<>();
        Map<String, Section> bySection = new LinkedHashMap<>();

        Set<String> skip = new HashSet<>(Arrays.asList(
                norm(prof.interpLabel), norm(prof.remarksLabel), "interpretation", "remarks",
                "clinicalinterpretation", "pathologistremarks", "doctorrecommendation",
                "radiologicalimpression", "radiologistremarks", "clinicalobservations", "referencerange"));

        for (Param p : prof.params) {
            String value = lookup(data, p, used);
            if (value == null || value.trim().isEmpty()) continue;
            String ref = (female && p.refFemale != null && !p.refFemale.isEmpty()) ? p.refFemale : p.refMale;
            String flag = prof.isFindings() ? "" : evaluateFlag(p.kind, value, ref);
            bySection.computeIfAbsent(p.section, Section::new)
                    .rows.add(new Row(p.section, p.name, value.trim(), ref == null ? "" : ref, p.unit == null ? "" : p.unit, flag));
        }

        // Anything submitted that the template does not know about is still reported.
        for (Map.Entry<String, String> e : data.entrySet()) {
            if (used.contains(e.getKey()) || skip.contains(norm(e.getKey()))) continue;
            String v = e.getValue();
            if (v == null || v.trim().isEmpty()) continue;
            String name = e.getKey();
            String unit = "";
            if (name.endsWith(")") && name.lastIndexOf('(') > 0) {
                unit = name.substring(name.lastIndexOf('(') + 1, name.length() - 1).trim();
                name = name.substring(0, name.lastIndexOf('(')).trim();
            }
            bySection.computeIfAbsent("Additional Parameters", Section::new)
                    .rows.add(new Row("Additional Parameters", name, v.trim(), "", unit, ""));
        }

        // Nothing structured stored (very old reports): fall back to the single summary result.
        if (bySection.isEmpty()) {
            String res = report.getResult();
            if (res != null && !res.trim().isEmpty()) {
                bySection.computeIfAbsent("Test Result", Section::new)
                        .rows.add(new Row("Test Result", "Primary Result", res.trim(), "", "", ""));
            }
        }
        return new ArrayList<>(bySection.values());
    }

    private static String lookup(Map<String, String> data, Param p, Set<String> used) {
        String want = norm(p.label());
        String wantName = norm(p.name);
        String fallbackKey = null;
        for (Map.Entry<String, String> e : data.entrySet()) {
            String k = norm(e.getKey());
            if (k.equals(want)) { used.add(e.getKey()); return e.getValue(); }
            if (fallbackKey == null && k.equals(wantName)) fallbackKey = e.getKey();
        }
        if (fallbackKey != null) { used.add(fallbackKey); return data.get(fallbackKey); }
        return null;
    }

    // ------------------------------------------------------------------ flags

    private static final Pattern NUM = Pattern.compile("\\d+(?:\\.\\d+)?");

    private static List<Double> numbers(String s) {
        List<Double> out = new ArrayList<>();
        Matcher m = NUM.matcher(s.replace(",", ""));
        while (m.find()) {
            try { out.add(Double.parseDouble(m.group())); } catch (Exception ignored) { }
        }
        return out;
    }

    /** Returns "Normal", "High", "Low", "Abnormal" or "" (no flag for descriptive results). */
    public static String evaluateFlag(String kind, String value, String ref) {
        if (value == null || value.trim().isEmpty()) return "";
        String v = value.trim().toLowerCase();
        if ("TEXT".equals(kind)) return "";
        if ("NEG".equals(kind)) {
            return v.matches(".*\\b(neg|negative|nil|absent|none|not seen|not detected|nd)\\b.*") ? "Normal" : "Abnormal";
        }
        List<Double> vals = numbers(v);
        if (vals.isEmpty()) {
            if (v.matches(".*\\b(nil|absent|none|nd)\\b.*")) vals.add(0.0);
            else return v.matches(".*(many|numerous|plenty|abundant|packed|\\+).*") ? "Abnormal" : "Normal";
        }
        double lo = Collections.min(vals), hi = Collections.max(vals);
        String r = ref == null ? "" : ref.replace(",", "").trim();
        Matcher range = Pattern.compile("^(-?\\d+(?:\\.\\d+)?)\\s*-\\s*(-?\\d+(?:\\.\\d+)?)").matcher(r);
        Matcher lt = Pattern.compile("^<\\s*(\\d+(?:\\.\\d+)?)").matcher(r);
        Matcher gt = Pattern.compile("^>\\s*(\\d+(?:\\.\\d+)?)").matcher(r);
        if (range.find()) {
            double a = Double.parseDouble(range.group(1)), b = Double.parseDouble(range.group(2));
            if (lo < a) return "Low";
            if (hi > b) return "High";
        } else if (lt.find()) {
            if (hi >= Double.parseDouble(lt.group(1))) return "High";
        } else if (gt.find()) {
            if (lo <= Double.parseDouble(gt.group(1))) return "Low";
        }
        return "Normal";
    }

    // ------------------------------------------------------------------ small helpers shared by HTML / PDF

    public static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public static double[] accentRgb(Profile p) {
        try {
            String h = p.accent.replace("#", "");
            return new double[]{
                    Integer.parseInt(h.substring(0, 2), 16) / 255.0,
                    Integer.parseInt(h.substring(2, 4), 16) / 255.0,
                    Integer.parseInt(h.substring(4, 6), 16) / 255.0};
        } catch (Exception e) {
            return new double[]{0.04, 0.3, 0.65};
        }
    }
}
