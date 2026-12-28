package com.autofik.sos.dto.request;

import com.autofik.sos.domain.enums.ReleaseReason;
import jakarta.validation.constraints.Size;

/**
 * Optional body of PATCH /sos/{id}/mechanic-release. Both fields are optional, so no body and {}
 * are the same as an older app's release: no reason.
 */
public record ReleaseJobRequest(ReleaseReason reason, @Size(max = 200) String note) {}
