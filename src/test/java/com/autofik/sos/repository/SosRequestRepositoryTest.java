package com.autofik.sos.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.SosRequest;
import com.autofik.sos.domain.enums.BidStatus;
import com.autofik.sos.domain.enums.SosStatus;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class SosRequestRepositoryTest extends RepositoryTestBase {

  @Autowired SosRequestRepository sosRequestRepository;

  @Test
  void lockStatus_returnsTheStoredStatus_andEmptyForAnUnknownTicket() {
    SosRequest sos = sos(user(), SosStatus.ARRIVED, "TOW", LAT, LNG);

    assertThat(sosRequestRepository.lockStatus(sos.getSosId())).contains("ARRIVED");
    assertThat(sosRequestRepository.lockStatus(UUID.randomUUID())).isEmpty();
  }

  @Test
  void findOpenIdsNear_returnsOnlyOpenNearbyTicketsOfASkillTheMechanicHas() {
    Mechanic m = mechanic(LAT, LNG, null, "TOW");
    SosRequest open = sos(user(), SosStatus.PENDING, "TOW", LAT + 0.01, LNG);
    SosRequest wrongSkill = sos(user(), SosStatus.PENDING, "BATTERY", LAT, LNG);
    SosRequest tooFar = sos(user(), SosStatus.PENDING, "TOW", LAT + 1.0, LNG); // ~111 km
    SosRequest notPending = sos(user(), SosStatus.ACCEPTED, "TOW", LAT, LNG);
    SosRequest windowClosed = sos(user(), SosStatus.PENDING, "TOW", LAT, LNG);
    windowClosed.setBiddingExpiresAt(LocalDateTime.now().minusMinutes(1));
    SosRequest alreadyBid = sos(user(), SosStatus.PENDING, "TOW", LAT, LNG);
    bid(alreadyBid, m, BidStatus.PENDING);
    em.flush();

    assertThat(sosRequestRepository.findOpenIdsNear(m.getMechanicId(), LocalDateTime.now(), 10))
        .containsExactly(open.getSosId())
        .doesNotContain(
            wrongSkill.getSosId(),
            tooFar.getSosId(),
            notPending.getSosId(),
            windowClosed.getSosId(),
            alreadyBid.getSosId());
  }

  @Test
  void findOpenIdsNear_matchesAnyOneOfTheTicketsRequiredTags() {
    Mechanic m = mechanic(LAT, LNG, null, "WHEEL ALIGN.");
    SosRequest flatTyre = sos(user(), SosStatus.PENDING, "FLAT_TYRE", LAT, LNG);
    flatTyre.setRequiredSkillTags(new String[] {"TYRE", "WHEEL ALIGN.", "MAINTENANCE"});
    SosRequest battery = sos(user(), SosStatus.PENDING, "BATTERY", LAT, LNG);
    battery.setRequiredSkillTags(new String[] {"ELECTRICAL", "DIAGNOSTIC"});
    em.flush();

    assertThat(sosRequestRepository.findOpenIdsNear(m.getMechanicId(), LocalDateTime.now(), 10))
        .containsExactly(flatTyre.getSosId());
  }

  @Test
  void findOpenIdsNear_matchAllTicket_isOpenToAnySkilledMechanic() {
    Mechanic skilled = mechanic(LAT, LNG, null, "BATTERY");
    Mechanic noSkills = mechanic(LAT, LNG, null);
    SosRequest other = sos(user(), SosStatus.PENDING, "OTHER", LAT, LNG);
    other.setRequiredSkillTags(new String[0]);
    other.setMatchAllSkills(true);
    em.flush();

    assertThat(
            sosRequestRepository.findOpenIdsNear(skilled.getMechanicId(), LocalDateTime.now(), 10))
        .containsExactly(other.getSosId());
    assertThat(
            sosRequestRepository.findOpenIdsNear(noSkills.getMechanicId(), LocalDateTime.now(), 10))
        .isEmpty();
  }

  @Test
  void findOpenIdsNear_isNewestFirst_andHonoursTheLimit() throws Exception {
    Mechanic m = mechanic(LAT, LNG, null, "TOW");
    SosRequest older = sos(user(), SosStatus.PENDING, "TOW", LAT, LNG);
    Thread.sleep(20); // createdAt has millisecond resolution
    SosRequest newer = sos(user(), SosStatus.PENDING, "TOW", LAT, LNG);

    assertThat(sosRequestRepository.findOpenIdsNear(m.getMechanicId(), LocalDateTime.now(), 10))
        .containsExactly(newer.getSosId(), older.getSosId());
    assertThat(sosRequestRepository.findOpenIdsNear(m.getMechanicId(), LocalDateTime.now(), 1))
        .containsExactly(newer.getSosId());
  }

  // ── addTravelled: distance summed from the mechanic's pings while ON_THE_WAY ──

  private long travelled(SosRequest sos) {
    em.flush();
    em.clear();
    return em.find(SosRequest.class, sos.getSosId()).getTravelledM();
  }

  @Test
  void addTravelled_addsTheStepFromTheStoredPosition_andKeepsAddingOnEachPing() {
    Mechanic m = mechanic(LAT, LNG, null, "TOW");
    SosRequest sos = sos(user(), SosStatus.ON_THE_WAY, "TOW", LAT + 0.02, LNG);
    bid(sos, m, BidStatus.ACCEPTED);
    em.flush();

    // 0.001 degrees of latitude is about 111 m.
    int rows =
        sosRequestRepository.addTravelled(
            sos.getSosId(), m.getMechanicId(), LAT + 0.001, LNG, 20, 3000);

    assertThat(rows).isEqualTo(1);
    assertThat(travelled(sos)).isBetween(105L, 117L);
    sosRequestRepository.addTravelled(
        sos.getSosId(), m.getMechanicId(), LAT + 0.001, LNG, 20, 3000);
    assertThat(travelled(sos)).isBetween(210L, 234L);
  }

  @Test
  void addTravelled_changesNothing_unlessTheTicketIsOnTheWayAndTheMechanicHoldsIt() {
    Mechanic m = mechanic(LAT, LNG, null, "TOW");
    Mechanic stranger = mechanic(LAT, LNG, null, "TOW");
    SosRequest arrived = sos(user(), SosStatus.ARRIVED, "TOW", LAT, LNG);
    bid(arrived, m, BidStatus.ACCEPTED);
    SosRequest onTheWay = sos(user(), SosStatus.ON_THE_WAY, "TOW", LAT, LNG);
    bid(onTheWay, m, BidStatus.ACCEPTED);
    em.flush();

    assertThat(
            sosRequestRepository.addTravelled(
                arrived.getSosId(), m.getMechanicId(), LAT + 0.001, LNG, 20, 3000))
        .isZero();
    assertThat(
            sosRequestRepository.addTravelled(
                onTheWay.getSosId(), stranger.getMechanicId(), LAT + 0.001, LNG, 20, 3000))
        .isZero();
    assertThat(travelled(arrived)).isZero();
    assertThat(travelled(onTheWay)).isZero();
  }

  @Test
  void addTravelled_ignoresGpsJitterAndBadFixes() {
    Mechanic m = mechanic(LAT, LNG, null, "TOW");
    SosRequest sos = sos(user(), SosStatus.ON_THE_WAY, "TOW", LAT, LNG);
    bid(sos, m, BidStatus.ACCEPTED);
    em.flush();

    // About 5 m: under the 20 m jitter floor. About 5.5 km: over the 3 km ceiling.
    assertThat(
            sosRequestRepository.addTravelled(
                sos.getSosId(), m.getMechanicId(), LAT + 0.00005, LNG, 20, 3000))
        .isZero();
    assertThat(
            sosRequestRepository.addTravelled(
                sos.getSosId(), m.getMechanicId(), LAT + 0.05, LNG, 20, 3000))
        .isZero();
    assertThat(travelled(sos)).isZero();
  }
}
