package com.intentplatform.intentintelligencems.config;

import java.util.List;

public record ExternalDependencyReadiness(
    boolean localStartupSafe, List<String> activeDependencies) {}
