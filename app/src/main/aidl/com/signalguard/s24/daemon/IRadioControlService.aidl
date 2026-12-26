package com.signalguard.s24.daemon;

interface IRadioControlService {
    int getUid();
    String execShell(String cmd, int timeoutMs);
    boolean setMobileDataEnabled(boolean enabled);
    boolean setAirplaneModeEnabled(boolean enabled);
    String getAirplaneModeState();
    boolean setAllowedNetworkMode(int subId, long bitmask, int legacyMode);
    boolean setPrivateDns(String mode, String specifier);
    int getDefaultDataSubId();
    void destroy();
}
