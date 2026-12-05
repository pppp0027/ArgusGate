package com.pppp.argusgate.core.config;

public record GatewayConfigUpdateResult(long oldVersion, long newVersion, int routeCount, int keyCount) { }
