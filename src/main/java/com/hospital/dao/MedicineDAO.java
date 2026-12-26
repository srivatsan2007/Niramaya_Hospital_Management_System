package com.hospital.dao;

import com.hospital.model.Medicine;
import com.hospital.service.StockManager;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Data Access Object for Medicine Inventory in Niramaya Hospitals.
 * All medicine data is stored in and read from the database only.
 */
public class MedicineDAO {

    public List<Medicine> getAllMedicines() {
        List<Medicine> list = new ArrayList<>();
        String sql = "SELECT * FROM medicines ORDER BY medicine_name ASC";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql);
             ResultSet rs = pstmt.executeQuery()) {
            while (rs.next()) {
                list.add(mapResultSetToMedicine(rs));
            }
        } catch (Exception e) {
            System.err.println("MedicineDAO getAllMedicines error: " + e.getMessage());
        }
        return list;
    }

    public List<Medicine> getPrescriptionAvailableMedicines() {
        List<Medicine> all = getAllMedicines();
        List<Medicine> available = new ArrayList<>();
        for (Medicine m : all) {
            if (m.getStatus() != null && !m.getStatus().equalsIgnoreCase("Expired")) {
                available.add(m);
            }
        }
        return available;
    }

    public Medicine getMedicineById(String medicineId) {
        if (medicineId == null || medicineId.trim().isEmpty()) return null;
        String sql = "SELECT * FROM medicines WHERE medicine_id = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, medicineId.trim());
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return mapResultSetToMedicine(rs);
                }
            }
        } catch (Exception e) {
            System.err.println("MedicineDAO getMedicineById error: " + e.getMessage());
        }
        return null;
    }

    public Medicine getMedicineByName(String name) {
        if (name == null || name.trim().isEmpty()) return null;
        String cleanName = name.trim().toLowerCase();

        String sql = "SELECT * FROM medicines WHERE LOWER(medicine_name) LIKE ? OR LOWER(medicine_name) = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, "%" + cleanName + "%");
            pstmt.setString(2, cleanName);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return mapResultSetToMedicine(rs);
                }
            }
        } catch (Exception e) {
            System.err.println("MedicineDAO getMedicineByName error: " + e.getMessage());
        }
        return null;
    }

    public synchronized String generateAutoMedicineId() {
        String sql = "SELECT COUNT(*) FROM medicines";
        int count = 125;
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                count += rs.getInt(1);
            }
        } catch (Exception ignored) {}
        return String.format("MED-%06d", count);
    }

    public boolean createMedicine(Medicine med) {
        if (med.getMedicineId() == null || med.getMedicineId().isEmpty()) {
            med.setMedicineId(generateAutoMedicineId());
        }
        if (med.getStatus() == null || med.getStatus().isEmpty()) {
            med.setStatus(StockManager.calculateStatus(med.getStockQuantity(), med.getMinimumStock(), med.getExpiryDate()));
        }

        String sql;
        if (DBConnection.isPostgreSQL()) {
            sql = "INSERT INTO medicines (medicine_id, medicine_name, generic_name, category, strength, dosage_form, manufacturer, batch_number, manufacturing_date, expiry_date, purchase_price, selling_price, unit_price, gst_percentage, stock_quantity, minimum_stock, rack_number, supplier_name, supplier_contact, storage_instructions, prescription_required, description, status, created_at, updated_at) " +
                  "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                  "ON CONFLICT (medicine_id) DO UPDATE SET " +
                  "medicine_name = EXCLUDED.medicine_name, generic_name = EXCLUDED.generic_name, category = EXCLUDED.category, strength = EXCLUDED.strength, dosage_form = EXCLUDED.dosage_form, " +
                  "stock_quantity = EXCLUDED.stock_quantity, minimum_stock = EXCLUDED.minimum_stock, selling_price = EXCLUDED.selling_price, unit_price = EXCLUDED.unit_price, " +
                  "expiry_date = EXCLUDED.expiry_date, status = EXCLUDED.status, updated_at = EXCLUDED.updated_at;";
        } else {
            sql = "INSERT OR REPLACE INTO medicines (medicine_id, medicine_name, generic_name, category, strength, dosage_form, manufacturer, batch_number, manufacturing_date, expiry_date, purchase_price, selling_price, unit_price, gst_percentage, stock_quantity, minimum_stock, rack_number, supplier_name, supplier_contact, storage_instructions, prescription_required, description, status, created_at, updated_at) " +
                  "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);";
        }
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, med.getMedicineId());
            pstmt.setString(2, med.getMedicineName());
            pstmt.setString(3, med.getGenericName());
            pstmt.setString(4, med.getCategory());
            pstmt.setString(5, med.getStrength());
            pstmt.setString(6, med.getDosageForm());
            pstmt.setString(7, med.getManufacturer());
            pstmt.setString(8, med.getBatchNumber());
            pstmt.setString(9, med.getManufacturingDate());
            pstmt.setString(10, med.getExpiryDate());
            pstmt.setDouble(11, med.getPurchasePrice());
            pstmt.setDouble(12, med.getSellingPrice());
            pstmt.setDouble(13, med.getSellingPrice());
            pstmt.setDouble(14, med.getGstPercentage());
            pstmt.setInt(15, med.getStockQuantity());
            pstmt.setInt(16, med.getMinimumStock());
            pstmt.setString(17, med.getRackNumber());
            pstmt.setString(18, med.getSupplierName());
            pstmt.setString(19, med.getSupplierContact());
            pstmt.setString(20, med.getStorageInstructions());
            pstmt.setString(21, med.getPrescriptionRequired());
            pstmt.setString(22, med.getDescription());
            pstmt.setString(23, med.getStatus());
            String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            pstmt.setString(24, med.getCreatedAt() != null ? med.getCreatedAt() : nowStr);
            pstmt.setString(25, nowStr);
            return pstmt.executeUpdate() > 0;
        } catch (Exception e) {
            System.err.println("MedicineDAO createMedicine error: " + e.getMessage());
            return false;
        }
    }

    public boolean updateMedicine(Medicine med) {
        med.setStatus(StockManager.calculateStatus(med.getStockQuantity(), med.getMinimumStock(), med.getExpiryDate()));

        String sql = "UPDATE medicines SET medicine_name = ?, generic_name = ?, category = ?, strength = ?, dosage_form = ?, manufacturer = ?, batch_number = ?, purchase_price = ?, selling_price = ?, unit_price = ?, gst_percentage = ?, stock_quantity = ?, minimum_stock = ?, expiry_date = ?, rack_number = ?, supplier_name = ?, supplier_contact = ?, storage_instructions = ?, prescription_required = ?, description = ?, status = ?, updated_at = ?, stock_updated_at = ? WHERE medicine_id = ?";
        String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, med.getMedicineName());
            pstmt.setString(2, med.getGenericName());
            pstmt.setString(3, med.getCategory());
            pstmt.setString(4, med.getStrength());
            pstmt.setString(5, med.getDosageForm());
            pstmt.setString(6, med.getManufacturer());
            pstmt.setString(7, med.getBatchNumber());
            pstmt.setDouble(8, med.getPurchasePrice());
            pstmt.setDouble(9, med.getSellingPrice());
            pstmt.setDouble(10, med.getSellingPrice());
            pstmt.setDouble(11, med.getGstPercentage());
            pstmt.setInt(12, med.getStockQuantity());
            pstmt.setInt(13, med.getMinimumStock());
            pstmt.setString(14, med.getExpiryDate());
            pstmt.setString(15, med.getRackNumber());
            pstmt.setString(16, med.getSupplierName());
            pstmt.setString(17, med.getSupplierContact());
            pstmt.setString(18, med.getStorageInstructions());
            pstmt.setString(19, med.getPrescriptionRequired());
            pstmt.setString(20, med.getDescription());
            pstmt.setString(21, med.getStatus());
            pstmt.setString(22, nowStr);
            pstmt.setString(23, nowStr);
            pstmt.setString(24, med.getMedicineId());
            return pstmt.executeUpdate() > 0;
        } catch (Exception e) {
            System.err.println("MedicineDAO updateMedicine error: " + e.getMessage());
            return false;
        }
    }

    public boolean updateStockAndStatus(String medicineId, int newStock, String newStatus) {
        String sql = "UPDATE medicines SET stock_quantity = ?, status = ?, updated_at = ?, stock_updated_at = ? WHERE medicine_id = ?";
        String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setInt(1, newStock);
            pstmt.setString(2, newStatus);
            pstmt.setString(3, nowStr);
            pstmt.setString(4, nowStr);
            pstmt.setString(5, medicineId);
            return pstmt.executeUpdate() > 0;
        } catch (Exception e) {
            System.err.println("MedicineDAO updateStockAndStatus error: " + e.getMessage());
            return false;
        }
    }

    public boolean saveMedicine(Medicine med) {
        return createMedicine(med);
    }

    public boolean updateStockQuantity(String medicineId, int newQuantity) {
        Medicine med = getMedicineById(medicineId);
        String status = StockManager.calculateStatus(newQuantity, med != null ? med.getMinimumStock() : 15, med != null ? med.getExpiryDate() : "");
        return updateStockAndStatus(medicineId, newQuantity, status);
    }

    public boolean deleteMedicine(String medicineId) {
        String sql = "DELETE FROM medicines WHERE medicine_id = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, medicineId);
            return pstmt.executeUpdate() > 0;
        } catch (Exception e) {
            System.err.println("MedicineDAO deleteMedicine error: " + e.getMessage());
            return false;
        }
    }

    private Medicine mapResultSetToMedicine(ResultSet rs) throws SQLException {
        Medicine m = new Medicine();
        m.setMedicineId(rs.getString("medicine_id"));
        m.setMedicineName(rs.getString("medicine_name"));
        try { m.setGenericName(rs.getString("generic_name")); } catch(Exception e) { m.setGenericName(m.getMedicineName()); }
        try { m.setCategory(rs.getString("category")); } catch(Exception e) { m.setCategory("Tablet"); }
        m.setStrength(rs.getString("strength"));
        try { m.setDosageForm(rs.getString("dosage_form")); } catch(Exception e) { m.setDosageForm("Tablet"); }
        m.setManufacturer(rs.getString("manufacturer"));
        try { m.setBatchNumber(rs.getString("batch_number")); } catch(Exception e) { m.setBatchNumber("BN-1000"); }
        try { m.setManufacturingDate(rs.getString("manufacturing_date")); } catch(Exception e) { m.setManufacturingDate("2024-01-01"); }
        m.setExpiryDate(rs.getString("expiry_date"));
        try { m.setPurchasePrice(rs.getDouble("purchase_price")); } catch(Exception e) { m.setPurchasePrice(rs.getDouble("unit_price") * 0.75); }
        try { m.setSellingPrice(rs.getDouble("selling_price")); } catch(Exception e) { m.setSellingPrice(rs.getDouble("unit_price")); }
        try { m.setGstPercentage(rs.getDouble("gst_percentage")); } catch(Exception e) { m.setGstPercentage(12.0); }
        m.setStockQuantity(rs.getInt("stock_quantity"));
        try { m.setMinimumStock(rs.getInt("minimum_stock")); } catch(Exception e) { m.setMinimumStock(15); }
        try { m.setRackNumber(rs.getString("rack_number")); } catch(Exception e) { m.setRackNumber("R-101"); }
        try { m.setSupplierName(rs.getString("supplier_name")); } catch(Exception e) { m.setSupplierName("Niramaya Medical Supplies"); }
        try { m.setSupplierContact(rs.getString("supplier_contact")); } catch(Exception e) { m.setSupplierContact("+91 98765 00000"); }
        try { m.setStorageInstructions(rs.getString("storage_instructions")); } catch(Exception e) { m.setStorageInstructions("Cool Dry Place"); }
        try { m.setPrescriptionRequired(rs.getString("prescription_required")); } catch(Exception e) { m.setPrescriptionRequired("No"); }
        try { m.setDescription(rs.getString("description")); } catch(Exception e) { m.setDescription(m.getMedicineName()); }
        try { m.setStatus(rs.getString("status")); } catch(Exception e) { m.setStatus(StockManager.calculateStatus(m.getStockQuantity(), m.getMinimumStock(), m.getExpiryDate())); }
        try { m.setCreatedAt(rs.getString("created_at")); } catch(Exception ignored) {}
        try { m.setUpdatedAt(rs.getString("updated_at")); } catch(Exception ignored) {}
        return m;
    }
}
