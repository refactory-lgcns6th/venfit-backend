package com.venfit.backend.rfq;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

interface RfqRepository extends JpaRepository<Rfq, UUID> {

    Optional<Rfq> findByPurchaseRequestLineIdAndStatus(UUID purchaseRequestLineId, String status);
}
