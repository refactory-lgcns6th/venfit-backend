package com.venfit.backend.rfq;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

interface RfqVendorRepository extends JpaRepository<RfqVendor, UUID> {

    Optional<RfqVendor> findByRfqIdAndVendorId(UUID rfqId, long vendorId);

    List<RfqVendor> findByRfqIdAndStatusOrderBySelectedAt(UUID rfqId, String status);

    boolean existsByRfqIdAndSentAtIsNotNull(UUID rfqId);
}
