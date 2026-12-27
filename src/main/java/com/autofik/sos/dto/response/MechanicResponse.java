package com.autofik.sos.dto.response;

import com.autofik.sos.domain.enums.MechanicRole;
import java.math.BigDecimal;
import java.util.UUID;

// completedJobs is filled only where a caller needs it (the bid list); null everywhere else.
public record MechanicResponse(
    UUID mechanicId,
    String fullName,
    String phoneNumber,
    String email,
    MechanicRole mechanicRole,
    String referralCode,
    String address,
    Integer serviceRadiusKm,
    BigDecimal avgRate,
    Integer rateCount,
    Boolean availableStatus,
    Double latitude,
    Double longitude,
    String profileImage,
    Long completedJobs) {

  public MechanicResponse withCompletedJobs(Long completedJobs) {
    return new MechanicResponse(
        mechanicId,
        fullName,
        phoneNumber,
        email,
        mechanicRole,
        referralCode,
        address,
        serviceRadiusKm,
        avgRate,
        rateCount,
        availableStatus,
        latitude,
        longitude,
        profileImage,
        completedJobs);
  }
}
