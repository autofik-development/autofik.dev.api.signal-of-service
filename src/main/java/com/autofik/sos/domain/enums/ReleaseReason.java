package com.autofik.sos.domain.enums;

/** Why the assigned mechanic backed out of an accepted job. Shown to the customer. */
public enum ReleaseReason {
  CUSTOMER_NOT_AT_LOCATION,
  ISSUE_DIFFERENT,
  NO_PARTS_OR_TOOLS,
  UNSAFE_VEHICLE,
  CUSTOMER_ASKED,
  OTHER
}
