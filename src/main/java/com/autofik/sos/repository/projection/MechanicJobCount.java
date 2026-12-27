package com.autofik.sos.repository.projection;

import java.util.UUID;

public record MechanicJobCount(UUID mechanicId, Long completedJobs) {}
