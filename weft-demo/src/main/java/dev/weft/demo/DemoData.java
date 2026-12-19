package dev.weft.demo;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class DemoData {

    private final Map<String, DemoOrder> orders = new LinkedHashMap<>();

    public DemoData() {
        orders.put("ORD-1042", new DemoOrder("ORD-1042", "Aarav Sharma", "Noise-cancelling headphones",
                new BigDecimal("1499.00"), true));
        orders.put("ORD-2087", new DemoOrder("ORD-2087", "Meera Iyer", "Python Crash Course",
                new BigDecimal("199.00"), true));
        orders.put("ORD-3150", new DemoOrder("ORD-3150", "Rohan Verma", "Smartwatch",
                new BigDecimal("5999.00"), true));
        orders.put("ORD-4004", new DemoOrder("ORD-4004", "Sneha Kapoor", "Mechanical keyboard",
                new BigDecimal("899.00"), true));
    }

    public List<DemoOrder> all() {
        return List.copyOf(orders.values());
    }

    public Optional<DemoOrder> find(String orderId) {
        return Optional.ofNullable(orders.get(orderId));
    }
}
