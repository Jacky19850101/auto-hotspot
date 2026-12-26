package com.jacky.teslahotspot.shizuku;

interface ITetherPrivilegedService {
    boolean startWifiTethering();
    boolean stopWifiTethering();
    boolean isWifiTetheringActive();
    int getConnectedWifiClientCount();
    String getDiagnostics();
    void destroy();
}
