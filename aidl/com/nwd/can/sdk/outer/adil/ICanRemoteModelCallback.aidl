package com.nwd.can.sdk.outer.adil;

interface ICanRemoteModelCallback {
    void onDistributeCanData(in byte[] packet);
}
