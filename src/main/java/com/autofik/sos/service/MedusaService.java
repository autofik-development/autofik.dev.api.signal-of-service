package com.autofik.sos.service;

import java.util.List;

/**
 * Service interface for interacting with and managing Medusa service integrations. Provides the
 * business logic abstraction layer for resolving and handling Medusa-specific entities.
 */
public interface MedusaService {

  /**
   * A resolved service group.
   *
   * @param key the functional key (upper-case), stored as the SOS problem type
   * @param skillTags the upper-case mechanic skill tags that can serve this group; never empty (it
   *     falls back to the key when the admin returned none)
   * @param matchAllSkills true when any mechanic with at least one skill tag can serve this group
   */
  record ServiceGroup(String key, List<String> skillTags, boolean matchAllSkills) {}

  /**
   * App release flags from {@code GET /store/app-version}.
   *
   * <p>A value of {@code 1} means skip billing; {@code 0} means billing is active. Billing is
   * active only when both platforms report {@code 0}.
   *
   * @param iosRelease {@code data.app.ios.app_release}
   * @param androidRelease {@code data.app.android.app_release}
   */
  record AppReleaseStatus(int iosRelease, int androidRelease) {
    public boolean isBillingActive() {
      return iosRelease == 0 && androidRelease == 0;
    }
  }

  /**
   * Resolves the key and the matching mechanic skill tags of a Medusa service group.
   *
   * @param serviceGroupId The unique identifier of the service group to look up.
   * @return The group's key and the skill tags a mechanic needs one of to be offered the SOS.
   * @throws jakarta.persistence.EntityNotFoundException if the service group is not found.
   * @throws com.autofik.sos.exception.ServiceUnavailableException if the external API call fails.
   */
  ServiceGroup resolveServiceGroup(String serviceGroupId);

  /**
   * Fetches the current iOS and Android {@code app_release} flags from Medusa's public store
   * endpoint ({@code GET /store/app-version}).
   *
   * @return The parsed iOS and Android release flags.
   * @throws com.autofik.sos.exception.ServiceUnavailableException if Medusa is unreachable or
   *     returns an incomplete payload.
   */
  AppReleaseStatus fetchAppVersion();
}
