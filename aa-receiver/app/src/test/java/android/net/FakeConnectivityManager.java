package android.net;

public class FakeConnectivityManager extends ConnectivityManager {
    public int stopTetheringCalls;

    public void stopTethering(int type) {
        stopTetheringCalls++;
    }
}
