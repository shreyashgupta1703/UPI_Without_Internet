package com.demo.upimesh.service;

import com.demo.upimesh.model.PaymentInstruction;

/** Everything SettlementService needs. The instruction has ALREADY been decrypted and signature-verified. */
public record SettlementCommand(PaymentInstruction instruction, String packetHash, String fingerprint,
                                String packetId, String keyId, String bridgeNodeId, int hopCount,
                                String requestId) {}
