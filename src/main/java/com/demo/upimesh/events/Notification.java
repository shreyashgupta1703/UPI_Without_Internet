package com.demo.upimesh.events;

public record Notification(String eventId, String recipientVpa, String kind, String message) {}
