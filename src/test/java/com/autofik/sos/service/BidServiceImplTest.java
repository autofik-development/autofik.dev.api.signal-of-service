package com.autofik.sos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.autofik.sos.domain.entity.BidSos;
import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.SosRequest;
import com.autofik.sos.domain.entity.User;
import com.autofik.sos.domain.entity.Vehicle;
import com.autofik.sos.domain.enums.BidStatus;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.event.BidAcceptedEvent;
import com.autofik.sos.dto.event.BidCancelledEvent;
import com.autofik.sos.dto.event.BidCreatedEvent;
import com.autofik.sos.dto.event.BidRejectedEvent;
import com.autofik.sos.dto.event.SosNotificationEvent;
import com.autofik.sos.dto.external.DistanceInfo;
import com.autofik.sos.dto.request.CreateBidRequest;
import com.autofik.sos.dto.request.UpdateBidStatusRequest;
import com.autofik.sos.dto.response.BidSosResponse;
import com.autofik.sos.dto.response.MechanicResponse;
import com.autofik.sos.kafka.producer.SosEventProducer;
import com.autofik.sos.mapper.BidSosMapper;
import com.autofik.sos.repository.BidSosRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.SosRequestRepository;
import com.autofik.sos.repository.projection.MechanicJobCount;
import com.autofik.sos.service.impl.BidServiceImpl;
import jakarta.persistence.EntityNotFoundException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;

@ExtendWith(MockitoExtension.class)
class BidServiceImplTest {

  @Mock BidSosRepository bidSosRepository;
  @Mock SosRequestRepository sosRequestRepository;
  @Mock MechanicRepository mechanicRepository;
  @Mock BidSosMapper bidSosMapper;
  @Mock GoogleMapsService googleMapsService;
  @Mock SosEventProducer sosEventProducer;
  @Mock SimpMessagingTemplate messagingTemplate;

  @Mock com.autofik.sos.repository.SosStatusHistoryRepository sosStatusHistoryRepository;
  @Mock com.autofik.sos.repository.SosOfferRepository sosOfferRepository;

  @Mock org.springframework.transaction.support.TransactionTemplate transactionTemplate;

  @Mock com.autofik.sos.service.SosService sosService;

  @Mock com.autofik.sos.service.impl.BillingGate billingGate;
  @InjectMocks BidServiceImpl bidService;

  private static final GeometryFactory GEO = new GeometryFactory(new PrecisionModel(), 4326);

  private final UUID sosId = UUID.randomUUID();
  private final UUID bidId = UUID.randomUUID();
  private final UUID mechanicId = UUID.randomUUID();
  private final UUID userId = UUID.randomUUID();

  private User user;
  private Vehicle vehicle;
  private Mechanic mechanic;
  private SosRequest pendingSos;
  private BidSos bid;
  private BidSosResponse bidResponse;

  @BeforeEach
  void setUp() {
    // @Value is not applied by @InjectMocks.
    org.springframework.test.util.ReflectionTestUtils.setField(bidService, "maxRoadEtaMinutes", 30);
    // By default the mechanic would have been offered the job.
    lenient().when(sosService.isEligibleMechanic(any(), any())).thenReturn(true);
    // create() runs its two database phases through the template; run the callback inline.
    lenient()
        .when(transactionTemplate.execute(any()))
        .thenAnswer(
            inv ->
                ((org.springframework.transaction.support.TransactionCallback<?>)
                        inv.getArgument(0))
                    .doInTransaction(null));
    // The ticket row lock re-reads the status from the database; by default the ticket is still
    // open.
    lenient().when(sosRequestRepository.lockStatus(sosId)).thenReturn(Optional.of("PENDING"));
    // Accepting also locks the mechanic's row and finds them free by default.
    lenient().when(mechanicRepository.lockById(mechanicId)).thenReturn(Optional.of(mechanicId));
    lenient().when(bidSosRepository.findActiveJob(mechanicId)).thenReturn(Optional.empty());
    // The stored status is re-read under the lock; by default it is whatever the test set on bid.
    lenient()
        .when(bidSosRepository.currentStatus(bidId))
        .thenAnswer(inv -> Optional.ofNullable(bid).map(BidSos::getStatus));
    user = User.builder().userId(userId).name("Alice").build();
    vehicle =
        Vehicle.builder()
            .id(UUID.randomUUID().toString())
            .carBrand("Honda")
            .carModel("Civic")
            .build();
    mechanic =
        Mechanic.builder()
            .mechanicId(mechanicId)
            .fullName("Bob")
            .phoneNumber("081")
            .email("bob@fix.com")
            .availableStatus(true)
            .build();
    pendingSos =
        SosRequest.builder()
            .sosId(sosId)
            .problemType("Flat Tire")
            .status(SosStatus.PENDING)
            .user(user)
            .vehicle(vehicle)
            .location(GEO.createPoint(new Coordinate(100.5018, 13.7563)))
            .build();
    bid =
        BidSos.builder()
            .bidId(bidId)
            .price(BigDecimal.valueOf(500))
            .sosRequest(pendingSos)
            .mechanic(mechanic)
            .build();
    bidResponse =
        new BidSosResponse(
            bidId,
            BigDecimal.valueOf(500),
            BidStatus.PENDING,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
  }

  // ── create ────────────────────────────────────────────────────────────────

  @Test
  void create_validRequest_savesAndReturnsResponse() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    assertThat(bidService.create(request)).isEqualTo(bidResponse);
    verify(bidSosRepository).save(any(BidSos.class));
    verify(sosOfferRepository).recordBid(sosId, mechanicId);
    verify(sosEventProducer).publishBidCreated(any(BidCreatedEvent.class));
    verify(sosEventProducer).publishNotification(any(SosNotificationEvent.class));
  }

  @Test
  void create_publishesBidCreatedEventWithRequestData() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.create(request);

    ArgumentCaptor<BidCreatedEvent> captor = ArgumentCaptor.forClass(BidCreatedEvent.class);
    verify(sosEventProducer).publishBidCreated(captor.capture());
    BidCreatedEvent event = captor.getValue();
    assertThat(event.sosId()).isEqualTo(sosId);
    assertThat(event.mechanicId()).isEqualTo(mechanicId);
    assertThat(event.price()).isEqualTo(BigDecimal.valueOf(500));
  }

  @Test
  void create_whenBillingRefuses_nothingIsSaved() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    org.mockito.Mockito.doThrow(
            new com.autofik.sos.exception.PlanRequiredException(
                com.autofik.sos.exception.PlanRequiredException.Reason.EXPIRED))
        .when(billingGate)
        .requireMechanic(mechanicId);

    assertThatThrownBy(() -> bidService.create(request))
        .isInstanceOf(com.autofik.sos.exception.PlanRequiredException.class);

    verify(bidSosRepository, never()).save(any(BidSos.class));
  }

  @Test
  void create_sosNotPending_throwsIllegalStateException() {
    SosRequest acceptedSos =
        SosRequest.builder()
            .sosId(sosId)
            .problemType("X")
            .status(SosStatus.ACCEPTED)
            .user(user)
            .vehicle(vehicle)
            .build();
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN);
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(acceptedSos));

    assertThatThrownBy(() -> bidService.create(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("PENDING");
  }

  @Test
  void create_mechanicNotAvailable_throwsIllegalStateException() {
    Mechanic unavailable =
        Mechanic.builder()
            .mechanicId(mechanicId)
            .fullName("Bob")
            .phoneNumber("081")
            .email("b@fix.com")
            .availableStatus(false)
            .build();
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN);
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(unavailable));

    assertThatThrownBy(() -> bidService.create(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not available");
  }

  @Test
  void create_duplicateBid_throwsIllegalStateException() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN);
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.findFirstBySosRequestSosIdAndMechanicMechanicIdOrderByBidAtDesc(
            sosId, mechanicId))
        .thenReturn(Optional.of(earlierBid(BidStatus.PENDING)));

    assertThatThrownBy(() -> bidService.create(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("already submitted");
  }

  @Test
  void create_mechanicNotEligibleForTheJob_isNotFoundAndNothingSaved() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN);
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(sosService.isEligibleMechanic(pendingSos, mechanicId)).thenReturn(false);

    assertThatThrownBy(() -> bidService.create(request))
        .isInstanceOf(EntityNotFoundException.class);

    verify(bidSosRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidCreated(any());
    verifyNoInteractions(googleMapsService);
  }

  private void stubBidWithRoadEta(long durationSeconds) {
    Point mechanicLocation = GEO.createPoint(new Coordinate(100.50, 13.75));
    Point sosLocation = pendingSos.getLocation();
    mechanic.setCurrentLocation(mechanicLocation);
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(googleMapsService.getDistanceInfo(mechanicLocation, sosLocation))
        .thenReturn(new DistanceInfo(9_000, durationSeconds, "9 km", "x"));
    lenient().when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    lenient().when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);
  }

  @Test
  void create_roadEtaOverTheCap_isRefusedAndNothingSaved() {
    stubBidWithRoadEta(30 * 60 + 1);

    assertThatThrownBy(
            () -> bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("too far");

    verify(bidSosRepository, never()).save(any());
  }

  @Test
  void create_roadEtaAtTheCap_orCapDisabled_isStored() {
    stubBidWithRoadEta(30 * 60);
    bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN));
    verify(bidSosRepository).save(any(BidSos.class));

    reset(bidSosRepository);
    lenient().when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    lenient().when(sosRequestRepository.lockStatus(sosId)).thenReturn(Optional.of("PENDING"));
    org.springframework.test.util.ReflectionTestUtils.setField(bidService, "maxRoadEtaMinutes", 0);
    stubBidWithRoadEta(10 * 3600);
    bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN));
    verify(bidSosRepository).save(any(BidSos.class));
  }

  @Test
  void create_mechanicHasCurrentLocation_enrichesBidWithDistanceInfo() {
    Point mechanicLocation = GEO.createPoint(new Coordinate(100.50, 13.75));
    Point sosLocation = GEO.createPoint(new Coordinate(100.55, 13.80));
    Mechanic mechanicWithLocation =
        Mechanic.builder()
            .mechanicId(mechanicId)
            .fullName("Bob")
            .phoneNumber("081")
            .email("bob@fix.com")
            .availableStatus(true)
            .currentLocation(mechanicLocation)
            .build();
    SosRequest sosWithLocation =
        SosRequest.builder()
            .sosId(sosId)
            .problemType("Flat Tire")
            .status(SosStatus.PENDING)
            .user(user)
            .vehicle(vehicle)
            .location(sosLocation)
            .build();

    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(sosWithLocation));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanicWithLocation));
    when(googleMapsService.getDistanceInfo(mechanicLocation, sosLocation))
        .thenReturn(new DistanceInfo(3200, 480, "3.2 km", "8 mins"));
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.create(request);

    ArgumentCaptor<BidSos> captor = ArgumentCaptor.forClass(BidSos.class);
    verify(bidSosRepository).save(captor.capture());
    BidSos saved = captor.getValue();
    assertThat(saved.getEstimatedDistanceM()).isEqualTo(3200);
    assertThat(saved.getEstimatedDurationS()).isEqualTo(480);
    assertThat(saved.getEstimatedDistanceText()).isEqualTo("3.2 km");
    assertThat(saved.getEstimatedDurationText()).isEqualTo("8 mins");
  }

  @Test
  void create_mechanicHasCurrentLocationButMapsReturnsNull_bidStillSaved() {
    Point mechanicLocation = GEO.createPoint(new Coordinate(100.50, 13.75));
    Point sosLocation = GEO.createPoint(new Coordinate(100.55, 13.80));
    Mechanic mechanicWithLocation =
        Mechanic.builder()
            .mechanicId(mechanicId)
            .fullName("Bob")
            .phoneNumber("081")
            .email("bob@fix.com")
            .availableStatus(true)
            .currentLocation(mechanicLocation)
            .build();
    SosRequest sosWithLocation =
        SosRequest.builder()
            .sosId(sosId)
            .problemType("Flat Tire")
            .status(SosStatus.PENDING)
            .user(user)
            .vehicle(vehicle)
            .location(sosLocation)
            .build();

    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(sosWithLocation));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanicWithLocation));
    when(googleMapsService.getDistanceInfo(any(), any())).thenReturn(null);
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.create(request);

    ArgumentCaptor<BidSos> captor = ArgumentCaptor.forClass(BidSos.class);
    verify(bidSosRepository).save(captor.capture());
    BidSos saved = captor.getValue();
    assertThat(saved.getEstimatedDistanceM()).isNull();
    assertThat(saved.getEstimatedDurationS()).isNull();
  }

  @Test
  void create_mechanicHasNoCurrentLocation_distanceNotQueried() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.create(request);

    verify(googleMapsService, never()).getDistanceInfo(any(), any());
  }

  // ── getBySosRequest / getByMechanic ───────────────────────────────────────

  @Test
  void getBySosRequest_ownerSeesEveryBid() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(bidSosRepository.findBySosRequestSosId(sosId)).thenReturn(List.of(bid));
    when(bidSosMapper.toResponseList(List.of(bid))).thenReturn(List.of(bidResponse));

    assertThat(bidService.getBySosRequest(sosId, null, userId)).containsExactly(bidResponse);
  }

  // The bid card shows "N jobs": one grouped query for the whole list, 0 for a mechanic with none.
  @Test
  void getBySosRequest_addsCompletedJobsFromOneGroupedQuery() {
    UUID otherMechanicId = UUID.randomUUID();
    BidSosResponse first = bidWithMechanic(mechanicId);
    BidSosResponse second = bidWithMechanic(otherMechanicId);
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(bidSosRepository.findBySosRequestSosId(sosId)).thenReturn(List.of(bid));
    when(bidSosMapper.toResponseList(List.of(bid))).thenReturn(List.of(first, second));
    when(bidSosRepository.countCompletedJobs(Set.of(mechanicId, otherMechanicId)))
        .thenReturn(List.of(new MechanicJobCount(mechanicId, 124L)));

    List<BidSosResponse> result = bidService.getBySosRequest(sosId, null, userId);

    assertThat(result.get(0).mechanic().completedJobs()).isEqualTo(124L);
    assertThat(result.get(1).mechanic().completedJobs()).isZero();
    verify(bidSosRepository, times(1)).countCompletedJobs(any());
  }

  private static BidSosResponse bidWithMechanic(UUID id) {
    MechanicResponse m =
        new MechanicResponse(
            id, "Bob", null, null, null, null, null, null, null, null, true, null, null, null,
            null);
    return new BidSosResponse(
        UUID.randomUUID(),
        BigDecimal.TEN,
        BidStatus.PENDING,
        null,
        null,
        null,
        null,
        null,
        null,
        m);
  }

  // The full list is a rival's price sheet — a mechanic gets their own bid and nothing else.
  @Test
  void getBySosRequest_otherMechanic_seesNoBids() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(bidSosRepository.findBySosRequestSosId(sosId)).thenReturn(List.of(bid));
    when(bidSosMapper.toResponseList(List.of())).thenReturn(List.of());

    assertThat(bidService.getBySosRequest(sosId, null, UUID.randomUUID())).isEmpty();
  }

  // ── gaps: missing rows ──

  @Test
  void create_unknownSos_isNotFound() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () -> bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void create_unknownMechanic_isNotFound() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () -> bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void getBySosRequest_unknownSos_isNotFound() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> bidService.getBySosRequest(sosId, null, userId))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void updateStatus_bidGoneUnderTheLock_isNotFound() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.currentStatus(bidId)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                bidService.updateStatus(
                    bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED)))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void create_biddingWindowAlreadyClosed_isConflict() {
    pendingSos.setBiddingExpiresAt(java.time.LocalDateTime.now().minusSeconds(5));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));

    assertThatThrownBy(
            () -> bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
        .hasMessageContaining("closed");
  }

  @Test
  void create_biddingWindowStillOpen_isAccepted() {
    pendingSos.setBiddingExpiresAt(java.time.LocalDateTime.now().plusMinutes(5));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    assertThat(bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
        .isEqualTo(bidResponse);
  }

  private BidSosResponse sortable(int price, Long distanceM, BigDecimal avgRate, boolean withMech) {
    com.autofik.sos.dto.response.MechanicResponse m =
        withMech
            ? new com.autofik.sos.dto.response.MechanicResponse(
                null, null, null, null, null, null, null, null, avgRate, null, null, null, null,
                null, null)
            : null;
    return new BidSosResponse(
        UUID.randomUUID(),
        BigDecimal.valueOf(price),
        BidStatus.PENDING,
        distanceM,
        null,
        null,
        null,
        null,
        null,
        m);
  }

  private List<BidSosResponse> sorted(
      com.autofik.sos.domain.enums.BidSortFilter filter, List<BidSosResponse> in) {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(bidSosRepository.findBySosRequestSosId(sosId)).thenReturn(List.of(bid));
    when(bidSosMapper.toResponseList(List.of(bid))).thenReturn(in);
    return bidService.getBySosRequest(sosId, filter, userId);
  }

  @Test
  void getBySosRequest_nearest_putsUnknownDistanceLast() {
    BidSosResponse far = sortable(1, 900L, null, false);
    BidSosResponse unknown = sortable(2, null, null, false);
    BidSosResponse near = sortable(3, 100L, null, false);

    assertThat(
            sorted(com.autofik.sos.domain.enums.BidSortFilter.NEAREST, List.of(far, unknown, near)))
        .containsExactly(near, far, unknown);
  }

  @Test
  void getBySosRequest_cheapest_lowestPriceFirst() {
    BidSosResponse dear = sortable(900, null, null, false);
    BidSosResponse cheap = sortable(100, null, null, false);

    assertThat(sorted(com.autofik.sos.domain.enums.BidSortFilter.CHEAPEST, List.of(dear, cheap)))
        .containsExactly(cheap, dear);
  }

  @Test
  void getBySosRequest_topRated_highestRateFirst_unratedTreatedAsZero() {
    BidSosResponse noMechanic = sortable(1, null, null, false);
    BidSosResponse unrated = sortable(2, null, null, true);
    BidSosResponse good = sortable(3, null, BigDecimal.valueOf(4.5), true);

    assertThat(
            sorted(
                com.autofik.sos.domain.enums.BidSortFilter.TOP_RATED,
                List.of(noMechanic, unrated, good)))
        .containsExactly(good, noMechanic, unrated);
  }

  @Test
  void getByMechanic_delegatesAndReturnsMappedList() {
    Pageable pageable = PageRequest.of(0, 20);
    when(bidSosRepository.findByMechanicMechanicId(mechanicId, pageable))
        .thenReturn(new PageImpl<>(List.of(bid)));
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    Page<BidSosResponse> result = bidService.getByMechanic(mechanicId, pageable);
    assertThat(result.getContent()).containsExactly(bidResponse);
  }

  // ── updateStatus ──────────────────────────────────────────────────────────

  @Test
  void updateStatus_rejected_setsStatusAndRespondedAt() {
    UpdateBidStatusRequest request = new UpdateBidStatusRequest(userId, BidStatus.REJECTED);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, request);

    assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
    assertThat(bid.getRespondedAt()).isNotNull();
    verify(bidSosRepository, never()).saveAll(anyList());
    verify(sosRequestRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidAccepted(any());
    // The customer turned this one bid down: the mechanic hears it (frame, push, Kafka).
    verify(sosEventProducer).publishBidRejected(any());
    verify(messagingTemplate)
        .convertAndSendToUser(
            eq(mechanicId.toString()),
            eq("/queue/sos-updates"),
            eq(java.util.Map.of("type", "BID_REJECTED", "sosId", sosId, "bidId", bidId)));
    verify(sosEventProducer)
        .publishNotification(
            argThat(n -> n.type().equals("BID_REJECTED") && n.recipientId().equals(mechanicId)));
  }

  // ── re-bid after a withdrawal ──────────────────────────────────────────────────

  private BidSos earlierBid(BidStatus status) {
    return BidSos.builder()
        .bidId(UUID.randomUUID())
        .price(BigDecimal.valueOf(300))
        .sosRequest(pendingSos)
        .mechanic(mechanic)
        .status(status)
        .build();
  }

  private void stubOpenTicketAndMechanic() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    lenient().when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    lenient().when(bidSosMapper.toResponse(any(BidSos.class))).thenReturn(bidResponse);
  }

  @Test
  void create_afterWithdrawing_replacesTheWithdrawnRowWithAFreshBid() {
    stubOpenTicketAndMechanic();
    BidSos withdrawn = earlierBid(BidStatus.CANCELLED);
    when(bidSosRepository.findFirstBySosRequestSosIdAndMechanicMechanicIdOrderByBidAtDesc(
            sosId, mechanicId))
        .thenReturn(Optional.of(withdrawn));

    bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN));

    org.mockito.InOrder order = inOrder(bidSosRepository);
    order.verify(bidSosRepository).delete(withdrawn);
    order.verify(bidSosRepository).flush();
    order.verify(bidSosRepository).save(any(BidSos.class));
  }

  @Test
  void create_whenTheEarlierBidIsLiveAcceptedOrRejected_isRefused() {
    for (BidStatus earlier : List.of(BidStatus.PENDING, BidStatus.ACCEPTED, BidStatus.REJECTED)) {
      reset(bidSosRepository);
      stubOpenTicketAndMechanic();
      when(bidSosRepository.findFirstBySosRequestSosIdAndMechanicMechanicIdOrderByBidAtDesc(
              sosId, mechanicId))
          .thenReturn(Optional.of(earlierBid(earlier)));

      assertThatThrownBy(
              () -> bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
          .as("earlier bid %s", earlier)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("already submitted");
      verify(bidSosRepository, never()).delete(any());
      verify(bidSosRepository, never()).save(any(BidSos.class));
    }
  }

  @Test
  void create_aMechanicWhoReleasedTheJob_cannotBidOnItAgain_evenThoughTheirBidIsCancelled() {
    stubOpenTicketAndMechanic();
    when(bidSosRepository.findFirstBySosRequestSosIdAndMechanicMechanicIdOrderByBidAtDesc(
            sosId, mechanicId))
        .thenReturn(Optional.of(earlierBid(BidStatus.CANCELLED)));
    when(sosStatusHistoryRepository.existsBySosRequestSosIdAndProposedByMechanicIdAndToStatus(
            sosId, mechanicId, SosStatus.PENDING))
        .thenReturn(true);

    assertThatThrownBy(
            () -> bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.TEN)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("released this job");
    verify(bidSosRepository, never()).delete(any());
    verify(bidSosRepository, never()).save(any(BidSos.class));
  }

  @SuppressWarnings("unchecked")
  private static java.util.Map<String, Object> asMap(Object payload) {
    return (java.util.Map<String, Object>) payload;
  }

  // ── live bidding pushes ───────────────────────────────────────────────────

  // The bidding window is 60 seconds. A push notification about a bid the open screen cannot
  // show is not a real-time auction.
  @Test
  void create_pushesTheNewBidToTheDriver() {
    CreateBidRequest request = new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500));
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.save(any(BidSos.class))).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.create(request);

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(messagingTemplate)
        .convertAndSendToUser(eq(userId.toString()), eq("/queue/sos-updates"), payload.capture());
    assertThat(asMap(payload.getValue()))
        .containsEntry("type", "BID_RECEIVED")
        .containsEntry("sosId", sosId)
        .containsEntry("bid", bidResponse);
  }

  // A losing mechanic is told their own bid lost and nothing else — the winning price is not
  // theirs to see.
  // Every loser gets the same push ({type, sosId}; their own bid id goes over the socket), so all
  // of them go out as one multi-recipient event: one Kafka record and one OneSignal request per
  // accept, not one per runner-up. Per-loser events made each accept a burst of pushes that the
  // ~570 ms-per-call consumer could not keep up with (bidding load test).
  // The accept is a status transition like any other: the winning mechanic proposed it (their bid)
  // and the driver approved it. Without this row the history skipped PENDING -> ACCEPTED.
  @Test
  void updateStatus_accepted_recordsPendingToAcceptedInTheStatusHistory() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosRepository.findBySosRequestSosIdAndStatus(sosId, BidStatus.PENDING))
        .thenReturn(List.of());
    when(sosRequestRepository.save(pendingSos)).thenReturn(pendingSos);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED));

    ArgumentCaptor<com.autofik.sos.domain.entity.SosStatusHistory> row =
        ArgumentCaptor.forClass(com.autofik.sos.domain.entity.SosStatusHistory.class);
    verify(sosStatusHistoryRepository).save(row.capture());
    assertThat(row.getValue().getFromStatus()).isEqualTo(SosStatus.PENDING);
    assertThat(row.getValue().getToStatus()).isEqualTo(SosStatus.ACCEPTED);
    assertThat(row.getValue().getProposedBy()).isSameAs(mechanic);
    assertThat(row.getValue().getApprovedBy()).isSameAs(user);
    assertThat(row.getValue().getApprovedStatus())
        .isEqualTo(com.autofik.sos.domain.enums.ApprovedStatus.ACCEPTED);
    assertThat(row.getValue().getSosRequest()).isSameAs(pendingSos);
    assertThat(row.getValue().getApproveAt()).isNotNull();
  }

  @Test
  void updateStatus_rejected_recordsNoStatusHistory() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.REJECTED));

    verify(sosStatusHistoryRepository, never()).save(any());
  }

  @Test
  void updateStatus_accepted_rejectsAllLosersInOneMultiRecipientPush() {
    List<BidSos> losers = new java.util.ArrayList<>();
    for (int i = 0; i < 3; i++) {
      losers.add(
          BidSos.builder()
              .bidId(UUID.randomUUID())
              .price(BigDecimal.valueOf(400 + i))
              .sosRequest(pendingSos)
              .mechanic(
                  Mechanic.builder()
                      .mechanicId(UUID.randomUUID())
                      .fullName("Loser " + i)
                      .phoneNumber("08" + i)
                      .availableStatus(true)
                      .build())
              .build());
    }
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosRepository.findBySosRequestSosIdAndStatus(sosId, BidStatus.PENDING))
        .thenReturn(losers);
    when(bidSosRepository.saveAll(anyList())).thenReturn(losers);
    when(sosRequestRepository.save(pendingSos)).thenReturn(pendingSos);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED));

    ArgumentCaptor<SosNotificationEvent> pushes =
        ArgumentCaptor.forClass(SosNotificationEvent.class);
    verify(sosEventProducer, atLeastOnce()).publishNotification(pushes.capture());
    List<SosNotificationEvent> rejected =
        pushes.getAllValues().stream().filter(e -> e.type().equals("BID_REJECTED")).toList();
    assertThat(rejected).hasSize(1);
    assertThat(rejected.get(0).recipientId()).isNull();
    assertThat(rejected.get(0).recipientIds())
        .containsExactlyInAnyOrderElementsOf(
            losers.stream().map(b -> b.getMechanic().getMechanicId()).toList());
  }

  @Test
  void updateStatus_accepted_notifiesLosersWithOnlyTheirOwnBidId() {
    UUID otherMechanicId = UUID.randomUUID();
    Mechanic otherMechanic =
        Mechanic.builder()
            .mechanicId(otherMechanicId)
            .fullName("Carol")
            .phoneNumber("082")
            .availableStatus(true)
            .build();
    BidSos otherBid =
        BidSos.builder()
            .bidId(UUID.randomUUID())
            .price(BigDecimal.valueOf(400))
            .sosRequest(pendingSos)
            .mechanic(otherMechanic)
            .build();
    UpdateBidStatusRequest request = new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosRepository.findBySosRequestSosIdAndStatus(sosId, BidStatus.PENDING))
        .thenReturn(List.of(otherBid));
    when(bidSosRepository.saveAll(anyList())).thenReturn(List.of(otherBid));
    when(sosRequestRepository.save(pendingSos)).thenReturn(pendingSos);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, request);

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(messagingTemplate)
        .convertAndSendToUser(
            eq(otherMechanicId.toString()), eq("/queue/sos-updates"), payload.capture());
    java.util.Map<String, Object> message = asMap(payload.getValue());
    assertThat(message)
        .containsEntry("type", "BID_REJECTED")
        .containsEntry("bidId", otherBid.getBidId());
    assertThat(message).doesNotContainKey("bid");
    assertThat(message.values()).doesNotContain((Object) bid.getPrice());
  }

  // The runner-ups the accept closes are told "no" at this moment; leaving respondedAt empty made
  // them the only rejected bids without a response time.
  @Test
  void updateStatus_accepted_stampsRespondedAtOnTheRunnerUpsItRejects() {
    BidSos otherBid =
        BidSos.builder()
            .bidId(UUID.randomUUID())
            .price(BigDecimal.valueOf(400))
            .sosRequest(pendingSos)
            .mechanic(
                Mechanic.builder()
                    .mechanicId(UUID.randomUUID())
                    .fullName("Runner-up")
                    .phoneNumber("0899")
                    .availableStatus(true)
                    .build())
            .build();
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosRepository.findBySosRequestSosIdAndStatus(sosId, BidStatus.PENDING))
        .thenReturn(List.of(otherBid));
    when(bidSosRepository.saveAll(anyList())).thenReturn(List.of(otherBid));
    when(sosRequestRepository.save(pendingSos)).thenReturn(pendingSos);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED));

    assertThat(otherBid.getStatus()).isEqualTo(BidStatus.REJECTED);
    assertThat(otherBid.getRespondedAt()).isNotNull();
  }

  // A bid the driver can still tap but the mechanic has withdrawn wastes the one thing nobody
  // has during a breakdown.
  @Test
  void cancel_removesTheBidFromTheDriverScreen() {
    bid.setStatus(BidStatus.PENDING);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.cancel(bidId, mechanicId);

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(messagingTemplate)
        .convertAndSendToUser(eq(userId.toString()), eq("/queue/sos-updates"), payload.capture());
    assertThat(asMap(payload.getValue()))
        .containsEntry("type", "BID_CANCELLED")
        .containsEntry("bidId", bidId);
  }

  // A driver accepted another bid between this bid's first status check and its insert: the
  // re-check under the row lock sees it and nothing is stored.
  @Test
  void create_ticketAcceptedWhileThisBidWasInFlight_refusedUnderTheLock_andNothingSaved() {
    when(sosRequestRepository.findById(sosId)).thenReturn(Optional.of(pendingSos));
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(sosRequestRepository.lockStatus(sosId)).thenReturn(Optional.of("ACCEPTED"));

    assertThatThrownBy(
            () ->
                bidService.create(new CreateBidRequest(mechanicId, sosId, BigDecimal.valueOf(500))))
        .isInstanceOf(IllegalStateException.class);

    verify(bidSosRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidCreated(any());
  }

  // A second accept on the same ticket waits on the lock, then sees ACCEPTED and touches no bid.
  @Test
  void updateStatus_accept_ticketNoLongerPendingUnderTheLock_refusedAndNoBidChanged() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(sosRequestRepository.lockStatus(sosId)).thenReturn(Optional.of("ACCEPTED"));

    assertThatThrownBy(
            () ->
                bidService.updateStatus(
                    bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED)))
        .isInstanceOf(IllegalStateException.class);

    assertThat(bid.getStatus()).isNotEqualTo(BidStatus.ACCEPTED);
    verify(bidSosRepository, never()).save(any());
    verify(bidSosRepository, never()).saveAll(anyList());
  }

  // The mechanic was accepted on another ticket meanwhile: refuse, change and send nothing.
  @Test
  void updateStatus_accept_mechanicAlreadyOnAJob_refusedNothingWrittenNothingSent() {
    BidSos otherJob =
        BidSos.builder()
            .bidId(UUID.randomUUID())
            .status(BidStatus.ACCEPTED)
            .sosRequest(pendingSos)
            .mechanic(mechanic)
            .build();
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.findActiveJob(mechanicId)).thenReturn(Optional.of(otherJob));

    assertThatThrownBy(
            () ->
                bidService.updateStatus(
                    bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED)))
        .isInstanceOf(IllegalStateException.class);

    assertThat(bid.getStatus()).isNotEqualTo(BidStatus.ACCEPTED);
    assertThat(pendingSos.getStatus()).isEqualTo(SosStatus.PENDING);
    verify(bidSosRepository, never()).save(any());
    verify(bidSosRepository, never()).saveAll(anyList());
    verify(sosRequestRepository, never()).save(any());
    verify(sosStatusHistoryRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidAccepted(any());
    verify(sosEventProducer, never()).publishBidRejected(any());
    verify(sosEventProducer, never()).publishNotification(any());
    verifyNoInteractions(messagingTemplate);
  }

  @Test
  void updateStatus_accept_mechanicRowMissing_throwsNotFoundAndWritesNothing() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(mechanicRepository.lockById(mechanicId)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                bidService.updateStatus(
                    bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED)))
        .isInstanceOf(EntityNotFoundException.class)
        .hasMessageContaining(mechanicId.toString());

    verify(bidSosRepository, never()).findActiveJob(any());
    verify(bidSosRepository, never()).save(any());
    verify(sosRequestRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidAccepted(any());
    verifyNoInteractions(messagingTemplate);
  }

  @Test
  void updateStatus_accept_locksTicketThenMechanicThenChecksJobBeforeAnyWrite() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED));

    var order = inOrder(sosRequestRepository, mechanicRepository, bidSosRepository);
    order.verify(sosRequestRepository).lockStatus(sosId);
    order.verify(mechanicRepository).lockById(mechanicId);
    order.verify(bidSosRepository).findActiveJob(mechanicId);
    order.verify(bidSosRepository).save(bid);
  }

  // The accept saves the whole ticket row, so the ticket must be read after the lock: a copy read
  // before it would write back an address or radius another transaction committed in between.
  @Test
  void updateStatus_takesTheTicketLockBeforeReadingTheTicket() {
    SosRequest ticket = spy(pendingSos);
    bid.setSosRequest(ticket);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED));

    var order = inOrder(sosRequestRepository, ticket);
    order.verify(sosRequestRepository).lockStatus(sosId);
    order.verify(ticket).getUser();
  }

  @Test
  void updateStatus_rejected_doesNotTakeTheMechanicLock() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, new UpdateBidStatusRequest(userId, BidStatus.REJECTED));

    verify(mechanicRepository, never()).lockById(any());
    verify(bidSosRepository, never()).findActiveJob(any());
  }

  @Test
  void updateStatus_accepted_autoRejectsOtherBidsAndUpdatesSosStatus() {
    BidSos otherBid =
        BidSos.builder()
            .bidId(UUID.randomUUID())
            .price(BigDecimal.valueOf(400))
            .sosRequest(pendingSos)
            .mechanic(mechanic)
            .build();
    UpdateBidStatusRequest request = new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosRepository.findBySosRequestSosIdAndStatus(sosId, BidStatus.PENDING))
        .thenReturn(List.of(otherBid));
    when(bidSosRepository.saveAll(anyList())).thenReturn(List.of(otherBid));
    when(sosRequestRepository.save(pendingSos)).thenReturn(pendingSos);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.updateStatus(bidId, request);

    assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
    assertThat(otherBid.getStatus()).isEqualTo(BidStatus.REJECTED);
    assertThat(pendingSos.getStatus()).isEqualTo(SosStatus.ACCEPTED);
    verify(bidSosRepository).saveAll(List.of(otherBid));
    verify(sosRequestRepository).save(pendingSos);

    ArgumentCaptor<BidAcceptedEvent> acceptedCaptor =
        ArgumentCaptor.forClass(BidAcceptedEvent.class);
    verify(sosEventProducer).publishBidAccepted(acceptedCaptor.capture());
    BidAcceptedEvent acceptedEvent = acceptedCaptor.getValue();
    assertThat(acceptedEvent.bidId()).isEqualTo(bidId);
    assertThat(acceptedEvent.sosId()).isEqualTo(sosId);
    assertThat(acceptedEvent.mechanicId()).isEqualTo(mechanicId);
    assertThat(acceptedEvent.userId()).isEqualTo(userId);
    assertThat(acceptedEvent.latitude()).isEqualTo(13.7563);
    assertThat(acceptedEvent.longitude()).isEqualTo(100.5018);
    ArgumentCaptor<Object> frames = ArgumentCaptor.forClass(Object.class);
    verify(messagingTemplate, atLeastOnce())
        .convertAndSendToUser(
            eq(mechanicId.toString()), eq("/queue/sos-updates"), frames.capture());
    @SuppressWarnings("unchecked")
    java.util.Map<String, Object> winnerFrame =
        (java.util.Map<String, Object>)
            frames.getAllValues().stream()
                .filter(
                    f -> f instanceof java.util.Map<?, ?> m && "BID_ACCEPTED".equals(m.get("type")))
                .findFirst()
                .orElseThrow();
    assertThat(winnerFrame)
        .containsEntry("bidId", bidId)
        .containsEntry("sosId", sosId)
        .containsEntry("mechanicId", mechanicId);

    ArgumentCaptor<BidRejectedEvent> rejectedCaptor =
        ArgumentCaptor.forClass(BidRejectedEvent.class);
    verify(sosEventProducer).publishBidRejected(rejectedCaptor.capture());
    assertThat(rejectedCaptor.getValue().sosId()).isEqualTo(sosId);
    assertThat(rejectedCaptor.getValue().bidIds()).containsExactly(otherBid.getBidId());

    verify(sosEventProducer, times(2)).publishNotification(any(SosNotificationEvent.class));
  }

  @Test
  void updateStatus_bidNotFound_throwsEntityNotFoundException() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                bidService.updateStatus(
                    bidId, new UpdateBidStatusRequest(userId, BidStatus.ACCEPTED)))
        .isInstanceOf(EntityNotFoundException.class)
        .hasMessageContaining(bidId.toString());
  }

  @Test
  void updateStatus_callerNotSosOwner_throwsAccessDenied() {
    UUID otherUserId = UUID.randomUUID();
    UpdateBidStatusRequest request = new UpdateBidStatusRequest(otherUserId, BidStatus.ACCEPTED);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));

    assertThatThrownBy(() -> bidService.updateStatus(bidId, request))
        .isInstanceOf(AccessDeniedException.class);

    verify(bidSosRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidAccepted(any());
    verify(sosRequestRepository).lockStatus(sosId);
  }

  @Test
  void updateStatus_cancelledStatus_throwsIllegalArgumentException() {
    UpdateBidStatusRequest request = new UpdateBidStatusRequest(userId, BidStatus.CANCELLED);

    assertThatThrownBy(() -> bidService.updateStatus(bidId, request))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("cancel endpoint");

    verify(bidSosRepository, never()).findById(any());
  }

  // ── cancel ────────────────────────────────────────────────────────────────

  @Test
  void cancel_pendingBidOwnedByMechanic_setsCancelledStatus() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));
    when(bidSosRepository.save(bid)).thenReturn(bid);
    when(bidSosMapper.toResponse(bid)).thenReturn(bidResponse);

    bidService.cancel(bidId, mechanicId);

    assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
    assertThat(bid.getRespondedAt()).isNotNull();

    ArgumentCaptor<BidCancelledEvent> captor = ArgumentCaptor.forClass(BidCancelledEvent.class);
    verify(sosEventProducer).publishBidCancelled(captor.capture());
    assertThat(captor.getValue().bidId()).isEqualTo(bidId);
    assertThat(captor.getValue().sosId()).isEqualTo(sosId);
    assertThat(captor.getValue().mechanicId()).isEqualTo(mechanicId);
    verify(sosEventProducer).publishNotification(any(SosNotificationEvent.class));
  }

  @Test
  void cancel_bidNotFound_throwsEntityNotFoundException() {
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> bidService.cancel(bidId, mechanicId))
        .isInstanceOf(EntityNotFoundException.class)
        .hasMessageContaining(bidId.toString());
  }

  @Test
  void cancel_callerNotBidOwner_throwsAccessDenied() {
    UUID otherMechanicId = UUID.randomUUID();
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));

    assertThatThrownBy(() -> bidService.cancel(bidId, otherMechanicId))
        .isInstanceOf(AccessDeniedException.class);

    verify(bidSosRepository, never()).save(any());
    verify(sosEventProducer, never()).publishBidCancelled(any());
  }

  @Test
  void cancel_bidNotPending_throwsIllegalStateException() {
    bid.setStatus(BidStatus.ACCEPTED);
    when(bidSosRepository.findById(bidId)).thenReturn(Optional.of(bid));

    assertThatThrownBy(() -> bidService.cancel(bidId, mechanicId))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("PENDING");

    verify(bidSosRepository, never()).save(any());
  }
}
