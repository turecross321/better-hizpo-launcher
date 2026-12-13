package com.nwd.can.sdk.outer.adil;

interface ICanRemote4OuterCallback {
    void onDistributeRawData(in byte[] data);
    void onDistributeCanData(in byte[] packet);
}
