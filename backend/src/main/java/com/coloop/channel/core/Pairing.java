package com.coloop.channel.core;

import java.util.Map;
import java.util.Set;

/** 通过在 gateway 上批准配对码（{@code channels.pair}）接纳新用户的 channel。 */
public interface Pairing {
    /** 配对码 → chat/user id */
    Map<String, String> pendingPairs();

    Set<String> allowed();

    /** 返回已批准的 id；未知配对码返回 null。 */
    String approvePairing(String code);
}
