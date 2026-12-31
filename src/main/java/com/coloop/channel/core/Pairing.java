package com.coloop.channel.core;

import java.util.Map;
import java.util.Set;

/** Channels that admit newcomers by a pairing code approved on the gateway ({@code channels.pair}). */
public interface Pairing {
    /** code → chat/user id */
    Map<String, String> pendingPairs();

    Set<String> allowed();

    /** Returns the approved id, or null for an unknown code. */
    String approvePairing(String code);
}
