package com.capsopasme.minereality;

oneway interface IVpnCallback {
    /**
     * @param node 当前节点名（未连接时可能为空）
     * @param connectedAt 连上时的 SystemClock.elapsedRealtime()，未连接为 0；切换节点不重置
     */
    void onStateChanged(int state, String error, String node, long connectedAt);
}
