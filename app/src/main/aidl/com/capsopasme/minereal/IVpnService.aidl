package com.capsopasme.minereal;

import com.capsopasme.minereal.IVpnCallback;

interface IVpnService {
    int getState();
    String getLastError();
    void stop();
    void reload();
    void registerCallback(IVpnCallback callback);
    void unregisterCallback(IVpnCallback callback);
}
