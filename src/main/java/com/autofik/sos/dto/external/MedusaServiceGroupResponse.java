package com.autofik.sos.dto.external;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Data Transfer Object (DTO) representing the wrapper response for a Medusa service group. Used to
 * unmarshal incoming JSON payloads from the external Medusa API service.
 *
 * @param serviceGroup The nested service group item details.
 */
public record MedusaServiceGroupResponse(
    @JsonProperty("service_group") ServiceGroupItem serviceGroup) {
  /**
   * Represents the specific properties of a single Service Group.
   *
   * @param id The unique identifier of the service group.
   * @param key The unique functional code or identifier key for the group.
   * @param label The human-readable display name of the service group.
   * @param matchAllSkills true when any skilled mechanic can serve this group (the "Other" group)
   * @param skillTags The mechanic skill tags that can serve this group; null or empty when the
   *     admin has not configured any.
   */
  public record ServiceGroupItem(
      String id,
      String key,
      String label,
      @JsonProperty("match_all_skills") Boolean matchAllSkills,
      @JsonProperty("skill_tags") List<SkillTag> skillTags) {}

  /**
   * One skill tag of a service group.
   *
   * @param id The tag's identifier in admin.
   * @param name The tag's name, compared to a mechanic's skill tags ignoring case.
   */
  public record SkillTag(String id, String name) {}
}
