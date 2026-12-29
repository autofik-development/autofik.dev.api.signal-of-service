package com.autofik.sos.dto.response;

import com.autofik.sos.domain.enums.SosStatus;
import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.With;

public record SosRequestResponse(
    UUID sosId,
    String problemType,
    String description,
    String locationAddress,
    SosStatus status,
    Double latitude,
    Double longitude,
    Integer broadcastRadiusKm,
    @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime createdAt,
    @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime updatedAt,
    @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime biddingExpiresAt,
    @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime jobStartedAt,
    @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime jobCompletedAt,
    Long durationSeconds,
    int rebroadcastCount,
    UserResponse user,
    VehicleResponse vehicle,
    MechanicResponse mechanic,
    // Only set on GET /sos/{id} for the owner, while the mechanic's request waits for an answer: a
    // completion request while the status is IN_PROGRESS, an arrival request while it is still
    // ON_THE_WAY. It is the historyId PATCH /sos/completion needs, so a customer who missed the
    // COMPLETION_REQUESTED or ARRIVAL_REQUESTED frame can still answer. Null otherwise.
    UUID pendingCompletionHistoryId,
    // When that request is approved automatically if nobody has answered: the countdown the app
    // shows. Set for the owner and for the assigned mechanic who made the request. Null whenever
    // no request is waiting.
    @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en")
        LocalDateTime pendingCompletionApproveBy,
    // Only set on GET /sos/{id} for the owner while the ticket is PENDING (the search screen):
    // how many mechanics were offered the ticket and how many of them have bid. Null otherwise.
    Integer offeredMechanicCount,
    Integer bidCount,
    // Metres the assigned mechanic has driven since accepting, summed from their location pings
    // while ON_THE_WAY. Approximate: pings are sampled, so a winding road reads a little short.
    Long travelledMeters,
    // Tokens this job charged the caller, never the other side: set on the cancel, release and
    // completion-approval answers, and on GET /sos/{id} once the job is COMPLETED or CANCELLED. 0
    // when Billing refused or skipped the charge, null when nothing was owed.
    @With Integer tokensCharged,
    // What the next step would charge the caller, before they confirm it. Only set on GET
    // /sos/{id} for the owner and the assigned mechanic, while the job is active.
    @With TokenCost tokenCost) {

  public SosRequestResponse withPendingCompletion(UUID historyId, LocalDateTime approveBy) {
    return new SosRequestResponse(
        sosId,
        problemType,
        description,
        locationAddress,
        status,
        latitude,
        longitude,
        broadcastRadiusKm,
        createdAt,
        updatedAt,
        biddingExpiresAt,
        jobStartedAt,
        jobCompletedAt,
        durationSeconds,
        rebroadcastCount,
        user,
        vehicle,
        mechanic,
        historyId,
        approveBy,
        offeredMechanicCount,
        bidCount,
        travelledMeters,
        tokensCharged,
        tokenCost);
  }

  public SosRequestResponse withSearchCounts(int offeredMechanicCount, int bidCount) {
    return new SosRequestResponse(
        sosId,
        problemType,
        description,
        locationAddress,
        status,
        latitude,
        longitude,
        broadcastRadiusKm,
        createdAt,
        updatedAt,
        biddingExpiresAt,
        jobStartedAt,
        jobCompletedAt,
        durationSeconds,
        rebroadcastCount,
        user,
        vehicle,
        mechanic,
        pendingCompletionHistoryId,
        pendingCompletionApproveBy,
        offeredMechanicCount,
        bidCount,
        travelledMeters,
        tokensCharged,
        tokenCost);
  }

  /** The ticket without the customer and the assigned mechanic: what a bidding mechanic sees. */
  public SosRequestResponse withoutParties() {
    return new SosRequestResponse(
        sosId,
        problemType,
        description,
        locationAddress,
        status,
        latitude,
        longitude,
        broadcastRadiusKm,
        createdAt,
        updatedAt,
        biddingExpiresAt,
        jobStartedAt,
        jobCompletedAt,
        durationSeconds,
        rebroadcastCount,
        null,
        vehicle,
        null,
        pendingCompletionHistoryId,
        pendingCompletionApproveBy,
        null,
        null,
        travelledMeters,
        null,
        null);
  }
}
