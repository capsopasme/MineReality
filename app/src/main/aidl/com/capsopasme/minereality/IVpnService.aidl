package com.capsopasme.minereality;

import com.capsopasme.minereality.IVpnCallback;

interface IVpnService {
    int getState();
    String getLastError();
    void stop();
    void reload();
    void registerCallback(IVpnCallback callback);
    void unregisterCallback(IVpnCallback callback);
}
