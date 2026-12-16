package com.example.purerfscanner.shizuku;

import android.telephony.CellInfo;

interface IPrivilegedRfService {
    void destroy() = 16777114;
    int getPrivilegedUid() = 1;
    String startAllCarrierScan(int subId, int ratMode) = 2;
    void stopAllCarrierScan() = 3;
    String pollScanStatus() = 4;
    List<CellInfo> getDiscoveredScanCells() = 5;
    void clearDiscoveredScanCells() = 6;
    List<CellInfo> getPrivilegedCellInfo(int subId) = 7;
    String getPhysicalChannelSummary() = 8;
    String getModemAndFiDiagnostics() = 9;
    String getDiscoveredOperatorsPayload() = 10;
    void setContinuousMode(boolean enabled) = 11;
}
