package vn.bachhoa.controller;

import vn.bachhoa.dao.ProductDAO;
import vn.bachhoa.dto.ProductDetailDTO;
import vn.bachhoa.model.Product;
import vn.bachhoa.model.ProductVariant;
import vn.bachhoa.model.ProductImage;
import vn.bachhoa.model.Category;
import vn.bachhoa.model.Supplier;
import vn.bachhoa.util.JsonUtil;
import vn.bachhoa.util.JPAUtil;

import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.persistence.EntityManager;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

/** ✅ Servlet xử lý API admin cho sản phẩm: /api/admin/products */
@WebServlet(urlPatterns = {"/api/admin/products", "/api/admin/products/*"})
public class AdminProductServlet extends HttpServlet {

    private final ProductDAO productDAO = new ProductDAO();

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json; charset=UTF-8");

        String path = Optional.ofNullable(req.getPathInfo()).orElse("").trim();

        try {
            if (path.isEmpty() || "/".equals(path)) {
                // Lấy tất cả sản phẩm cho admin
                handleAdminList(req, resp);
                return;
            }

            String[] parts = Arrays.stream(path.split("/"))
                    .filter(s -> s != null && !s.isBlank())
                    .toArray(String[]::new);

            Integer id = tryParseInt(parts[0]);
            if (id == null) {
                writeError(resp, 400, "Invalid product id");
                return;
            }

            if (parts.length == 1) {
                handleAdminDetail(id, resp);
            } else {
                writeError(resp, 404, "Not found");
            }

        } catch (Exception ex) {
            ex.printStackTrace();
            writeError(resp, 500, rootCauseMessage(ex));
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json; charset=UTF-8");
        
        try {
            // Parse JSON from request body
            Map<String, Object> data = JsonUtil.parseJson(req);
            
            // Validate required fields
            if (!validateProductData(data)) {
                writeError(resp, 400, "Missing required fields: name, basePrice, categoryId, supplierId");
                return;
            }
            
            // Create new product entity (không tự tạo variants và images)
            Product product = mapToProductBasic(data);
            
            // Lấy stock và imageUrl từ data
            Integer stock = 0;
            if (data.containsKey("stock")) {
                Object stockObj = data.get("stock");
                if (stockObj instanceof Number) {
                    stock = ((Number) stockObj).intValue();
                }
            }
            
            String imageUrl = null;
            if (data.containsKey("imageUrl")) {
                imageUrl = (String) data.get("imageUrl");
            }
            
            Product created = productDAO.createProduct(product, stock, imageUrl);

            if (created != null) {
                ProductDetailDTO dto = productDAO.findDetailDTOById(created.getProductId());
                JsonUtil.ok(resp, wrap(dto));
            } else {
                writeError(resp, 400, "Failed to create product");
            }
        } catch (Exception ex) {
            ex.printStackTrace();
            writeError(resp, 500, rootCauseMessage(ex));
        }
    }

    @Override
    protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json; charset=UTF-8");
        
        String path = Optional.ofNullable(req.getPathInfo()).orElse("").trim();
        
        try {
            if (path.isEmpty() || "/".equals(path)) {
                writeError(resp, 400, "Product ID required");
                return;
            }

            String[] parts = Arrays.stream(path.split("/"))
                    .filter(s -> s != null && !s.isBlank())
                    .toArray(String[]::new);

            Integer id = tryParseInt(parts[0]);
            if (id == null) {
                writeError(resp, 400, "Invalid product id");
                return;
            }

            // Parse JSON from request body
            Map<String, Object> data = JsonUtil.parseJson(req);
            
            // Update product using EntityManager transaction
            EntityManager em = JPAUtil.getEntityManager();
            try {
                em.getTransaction().begin();

                // Lấy Product với eager loading category và supplier
                String jpql = "SELECT p FROM Product p " +
                             "LEFT JOIN FETCH p.category " +
                             "LEFT JOIN FETCH p.supplier " +
                             "WHERE p.productId = :id";
                Product existing = em.createQuery(jpql, Product.class)
                                   .setParameter("id", id)
                                   .getSingleResult();

                if (existing == null) {
                    em.getTransaction().rollback();
                    writeError(resp, 404, "Product not found");
                    return;
                }

                // Update fields from request data
                updateProductFromData(existing, data, em);

                // Save changes
                Product updated = em.merge(existing);
                em.getTransaction().commit();

                ProductDetailDTO dto = new ProductDetailDTO(updated);
                JsonUtil.ok(resp, wrap(dto));

            } catch (Exception e) {
                if (em.getTransaction().isActive()) {
                    em.getTransaction().rollback();
                }
                throw e;
            } finally {
                em.close();
            }

        } catch (Exception ex) {
            ex.printStackTrace();
            writeError(resp, 500, rootCauseMessage(ex));
        }
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json; charset=UTF-8");
        
        String path = Optional.ofNullable(req.getPathInfo()).orElse("").trim();
        
        try {
            if (path.isEmpty() || "/".equals(path)) {
                writeError(resp, 400, "Product ID required");
                return;
            }

            String[] parts = Arrays.stream(path.split("/"))
                    .filter(s -> s != null && !s.isBlank())
                    .toArray(String[]::new);

            Integer id = tryParseInt(parts[0]);
            if (id == null) {
                writeError(resp, 400, "Invalid product id");
                return;
            }

            // Check if product exists
            ProductDetailDTO existing = productDAO.findDetailDTOById(id);
            if (existing == null) {
                writeError(resp, 404, "Product not found");
                return;
            }

            productDAO.deleteProduct(id);
            JsonUtil.ok(resp, Map.of("message", "Product deleted successfully", "id", id));

        } catch (Exception ex) {
            ex.printStackTrace();
            writeError(resp, 500, ex.getMessage());
        }
    }

    /** 🔹 Danh sách sản phẩm cho admin (bao gồm inactive) */
    private void handleAdminList(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        // Get all products including inactive
        List<ProductDetailDTO> list = productDAO.findAllDetailDTO();
        JsonUtil.ok(resp, wrap(list));
    }

    /** 🔹 Chi tiết sản phẩm cho admin */
    private void handleAdminDetail(Integer id, HttpServletResponse resp) throws IOException {
        ProductDetailDTO dto = productDAO.findDetailDTOById(id);
        if (dto == null) {
            writeError(resp, 404, "Product not found");
            return;
        }
        JsonUtil.ok(resp, wrap(dto));
    }

    /** 🔹 Validate product data */
    private boolean validateProductData(Map<String, Object> data) {
        return data.containsKey("name") && 
               data.get("name") != null && 
               !((String) data.get("name")).trim().isEmpty() &&
               data.containsKey("basePrice") &&
               data.get("basePrice") != null &&
               data.containsKey("categoryId") &&
               data.get("categoryId") != null &&
               data.containsKey("supplierId") &&
               data.get("supplierId") != null;
    }

    /** 🔹 Helper: Map request data to Product entity (basic info only, no variants/images) */
    private Product mapToProductBasic(Map<String, Object> data) {
        Product product = new Product();

        if (data.containsKey("name")) {
            product.setName(((String) data.get("name")).trim());
        }
        if (data.containsKey("description")) {
            product.setDescription((String) data.get("description"));
        }
        if (data.containsKey("sku")) {
            product.setSku((String) data.get("sku"));
        } else {
            // Tự động tạo SKU nếu không có
            product.setSku("AUTO-" + System.currentTimeMillis());
        }
        if (data.containsKey("basePrice")) {
            Object price = data.get("basePrice");
            if (price instanceof Number) {
                product.setBasePrice(BigDecimal.valueOf(((Number) price).doubleValue()));
            }
        }
        if (data.containsKey("categoryId")) {
            Object categoryId = data.get("categoryId");
            if (categoryId instanceof Number) {
                Category category = new Category();
                category.setCategoryId(((Number) categoryId).intValue());
                product.setCategory(category);
            }
        }
        if (data.containsKey("supplierId")) {
            Object supplierId = data.get("supplierId");
            if (supplierId instanceof Number) {
                Supplier supplier = new Supplier();
                supplier.setSupplierId(((Number) supplierId).intValue());
                product.setSupplier(supplier);
            }
        }
        
        return product;
    }

    /** 🔹 Helper: Update existing product from request data */
    private void updateProductFromData(Product product, Map<String, Object> data, EntityManager em) {
        if (data.containsKey("name")) {
            product.setName(((String) data.get("name")).trim());
        }
        if (data.containsKey("description")) {
            product.setDescription((String) data.get("description"));
        }
        if (data.containsKey("sku")) {
            product.setSku((String) data.get("sku"));
        }
        if (data.containsKey("basePrice")) {
            Object price = data.get("basePrice");
            if (price instanceof Number) {
                BigDecimal newPrice = BigDecimal.valueOf(((Number) price).doubleValue());
                product.setBasePrice(newPrice);
                
                // 🔧 Sync default variant price to match basePrice
                if (product.getVariants() != null && !product.getVariants().isEmpty()) {
                    product.getVariants().forEach(variant -> {
                        if ("Mặc định".equals(variant.getAttributes())) {
                            variant.setPrice(newPrice);
                        }
                    });
                }
            }
        }
        if (data.containsKey("categoryId")) {
            Object categoryId = data.get("categoryId");
            if (categoryId instanceof Number) {
                Category category = em.find(Category.class, ((Number) categoryId).intValue());
                product.setCategory(category);
            }
        }
        if (data.containsKey("supplierId")) {
            Object supplierId = data.get("supplierId");
            if (supplierId instanceof Number) {
                Supplier supplier = em.find(Supplier.class, ((Number) supplierId).intValue());
                product.setSupplier(supplier);
            }
        }
        
        // 🔧 Update stock quantity for default variant
        if (data.containsKey("stock")) {
            Object stock = data.get("stock");
            if (stock instanceof Number) {
                int stockQuantity = ((Number) stock).intValue();
                
                // Tìm variant mặc định và update stock
                if (product.getVariants() != null && !product.getVariants().isEmpty()) {
                    ProductVariant defaultVariant = product.getVariants().stream()
                        .filter(v -> "Mặc định".equals(v.getAttributes()))
                        .findFirst()
                        .orElse(null);
                    
                    if (defaultVariant != null) {
                        defaultVariant.setStockQuantity(stockQuantity);
                    }
                } else {
                    // Nếu chưa có variant nào, tạo variant mặc định mới
                    ProductVariant defaultVariant = new ProductVariant();
                    defaultVariant.setProduct(product);
                    defaultVariant.setVariantSku(product.getSku() + "-DEFAULT");
                    defaultVariant.setAttributes("Mặc định");
                    defaultVariant.setPrice(product.getBasePrice());
                    defaultVariant.setStockQuantity(stockQuantity);

                    List<ProductVariant> variants = new ArrayList<>();
                    variants.add(defaultVariant);
                    product.setVariants(variants);
                }
            }
        }
        
        // 🔧 Update image URL
        if (data.containsKey("imageUrl")) {
            String imageUrl = (String) data.get("imageUrl");
            if (imageUrl != null && !imageUrl.trim().isEmpty()) {
                // Xóa images cũ nếu có
                if (product.getImages() != null) {
                    product.getImages().clear();
                } else {
                    product.setImages(new ArrayList<>());
                }
                
                // Thêm image mới
                ProductImage productImage = new ProductImage();
                productImage.setProduct(product);
                productImage.setImageUrl(imageUrl.trim());
                product.getImages().add(productImage);
            }
        }
    }

    // Helper methods
    private static Map<String, Object> wrap(Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", data);
        return m;
    }

    private static void writeError(HttpServletResponse resp, int code, String msg) throws IOException {
        JsonUtil.writeJson(resp, Map.of("error", msg), code);
    }

    private static Integer tryParseInt(String s) {
        try { return (s == null || s.isBlank()) ? null : Integer.parseInt(s); }
        catch (Exception e) { return null; }
    }

    private static String rootCauseMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getMessage() != null ? cause.getMessage() : ex.getMessage();
    }
}
