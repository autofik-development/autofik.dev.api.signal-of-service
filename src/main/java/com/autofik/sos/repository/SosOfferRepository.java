package com.autofik.sos.repository;

import com.autofik.sos.domain.entity.SosOffer;
import com.autofik.sos.repository.projection.OfferStats;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface SosOfferRepository extends JpaRepository<SosOffer, UUID> {

  /** Records that these mechanics were offered the ticket; an existing row is left as it is. */
  @Transactional
  @Modifying
  @Query(
      value =
          "INSERT INTO sos_offer (id, sos_id, mechanic_id, offered_at) "
              + "SELECT gen_random_uuid(), :sosId, m, now() FROM unnest(CAST(:mechanicIds AS uuid[])) AS m "
              + "ON CONFLICT (sos_id, mechanic_id) DO NOTHING",
      nativeQuery = true)
  int recordOffered(@Param("sosId") UUID sosId, @Param("mechanicIds") UUID[] mechanicIds);

  /**
   * Marks the mechanic's first bid on the ticket. Inserts the row when none exists (an offer that
   * reached them through the reconnect sync, which is a read and records nothing).
   */
  @Transactional
  @Modifying
  @Query(
      value =
          "INSERT INTO sos_offer (id, sos_id, mechanic_id, offered_at, bid_at) "
              + "VALUES (gen_random_uuid(), :sosId, :mechanicId, now(), now()) "
              + "ON CONFLICT (sos_id, mechanic_id) "
              + "DO UPDATE SET bid_at = COALESCE(sos_offer.bid_at, now())",
      nativeQuery = true)
  int recordBid(@Param("sosId") UUID sosId, @Param("mechanicId") UUID mechanicId);

  /** Mechanics offered this ticket, for the customer's search screen. */
  long countBySosId(UUID sosId);

  /** Of those, the ones that have bid at least once. */
  long countBySosIdAndBidAtIsNotNull(UUID sosId);

  default void recordOffered(UUID sosId, Collection<UUID> mechanicIds) {
    recordOffered(sosId, mechanicIds.toArray(UUID[]::new));
  }

  /**
   * Offer acceptance rollup for the mechanic summary. Counts offers the mechanic bid on plus
   * closed/expired offers they ignored; currently-open unbid offers are excluded so live tenders do
   * not depress the rate before the mechanic has a chance to answer.
   */
  @Query(
      """
      SELECT new com.autofik.sos.repository.projection.OfferStats(
        COUNT(o),
        COUNT(o.bidAt)
      )
      FROM SosOffer o
      JOIN SosRequest s ON s.sosId = o.sosId
      WHERE o.mechanicId = :mechanicId
        AND (o.bidAt IS NOT NULL
             OR s.status <> com.autofik.sos.domain.enums.SosStatus.PENDING
             OR s.biddingExpiresAt <= :now)
      """)
  OfferStats aggregateOfferStats(
      @Param("mechanicId") UUID mechanicId, @Param("now") LocalDateTime now);
}
