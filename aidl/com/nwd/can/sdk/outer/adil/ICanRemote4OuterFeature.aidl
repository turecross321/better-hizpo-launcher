// Reconstructed from CanAllInOne v.25.08.22A_3.0[1157]. "adil" is the vendor's spelling.
// Explicit ids keep transaction codes matching the vendor binder (code = id + 1).
package com.nwd.can.sdk.outer.adil;

import com.nwd.can.sdk.outer.adil.ICanRemote4OuterCallback;
import com.nwd.can.sdk.outer.adil.ICanRemoteModelCallback;

interface ICanRemote4OuterFeature {
    void sendCanData(in byte[] packet) = 0;
    void initSdkCfg(String channel, String key, byte paramJoin, String extra) = 1;
    void addCallBack4Outerface(ICanRemote4OuterCallback cb) = 2;
    void removeCallBack4Outerface(ICanRemote4OuterCallback cb) = 3;
    void doCheckSumAndWriteData2Uart4CanBox(in byte[] frame) = 4;
    // ids 5-7 (generateNullProtocal, getProtocalStartOffset, getDataType) are left out:
    // the service's onTransact returns false, so return values do not reach the caller.
    void addAirCallBack(ICanRemoteModelCallback cb) = 8;
    void removeAirCallBack(ICanRemoteModelCallback cb) = 9;
    void addDoorCallBack(ICanRemoteModelCallback cb) = 10;
    void removeDoorCallBack(ICanRemoteModelCallback cb) = 11;
    void addSWCAngleCallBack(ICanRemoteModelCallback cb) = 12;
    void removeSWCAngleCallBack(ICanRemoteModelCallback cb) = 13;
    void addRadarCallBack(ICanRemoteModelCallback cb) = 14;
    void removeRadarCallBack(ICanRemoteModelCallback cb) = 15;
    void addCarInfoCallBack(ICanRemoteModelCallback cb) = 16;
    void removeCarInfoCallBack(ICanRemoteModelCallback cb) = 17;
    void addCanVolumeCallBack(ICanRemoteModelCallback cb) = 18;
    void removeCanVolumeCallBack(ICanRemoteModelCallback cb) = 19;
    void addCameraCallBack(ICanRemoteModelCallback cb) = 20;
    void removeCameraCallBack(ICanRemoteModelCallback cb) = 21;
    void addCanDataCallBack(ICanRemoteModelCallback cb) = 22;
    void removeCanDataCallBack(ICanRemoteModelCallback cb) = 23;
    void addCanSettingCallBack(ICanRemoteModelCallback cb) = 24;
    void removeCanSettingCallBack(ICanRemoteModelCallback cb) = 25;
}
