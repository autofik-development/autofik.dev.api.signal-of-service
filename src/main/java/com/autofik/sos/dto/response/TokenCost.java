package com.autofik.sos.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Tokens each action would charge the caller right now, for the screen that asks them to confirm
 * it. An action the caller cannot take, or that charges nothing, is left out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TokenCost(Integer onCancel, Integer onRelease, Integer onComplete) {}
