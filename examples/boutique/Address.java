package boutique;

import jakarta.persistence.*;

@Embeddable
public class Address {
    private String street;

    private String city;

    @Column(name = "zip_code", length = 10)
    private String zipCode;
}
