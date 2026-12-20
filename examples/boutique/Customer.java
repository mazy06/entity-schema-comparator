package boutique;

import jakarta.persistence.*;
import java.time.LocalDate;

@Entity
@Table(name = "customers")
public class Customer {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String email;

    private String fullName;

    private LocalDate birthDate;

    private boolean newsletter;

    @Embedded
    private Address address;
}
