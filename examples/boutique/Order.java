package boutique;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "orders")
public class Order {
    public enum Status { PENDING, PAID, SHIPPED, RETURNED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    private Customer customer;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(precision = 12, scale = 4)
    private BigDecimal total;

    private Instant createdAt;

    private String trackingNumber;

    @OneToMany(mappedBy = "order")
    private List<OrderLine> lines;
}
