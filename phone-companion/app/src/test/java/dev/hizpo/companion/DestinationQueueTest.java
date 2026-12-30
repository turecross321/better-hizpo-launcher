package dev.hizpo.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DestinationQueueTest {

    @Test
    public void parsesGeoUris() {
        DestinationQueue.Destination bare = DestinationQueue.parseSharedText("geo:60.1699,24.9384", null);
        assertTrue(bare.hasCoords);
        assertEquals(60.1699, bare.lat, 0.0001);
        assertEquals(24.9384, bare.lon, 0.0001);

        DestinationQueue.Destination labeled = DestinationQueue.parseSharedText(
                "geo:0,0?q=60.1699,24.9384(Kamppi+Shopping+Center)", null);
        assertTrue(labeled.hasCoords);
        assertEquals("Kamppi Shopping Center", labeled.name);
        assertEquals(60.1699, labeled.lat, 0.0001);
        assertEquals(24.9384, labeled.lon, 0.0001);

        DestinationQueue.Destination addressOnly = DestinationQueue.parseSharedText(
                "geo:0,0?q=Mannerheimintie+10,+Helsinki", null);
        assertFalse(addressOnly.hasCoords);
        assertEquals("Mannerheimintie 10, Helsinki", addressOnly.query);
        assertEquals("Mannerheimintie 10, Helsinki", addressOnly.name);
    }

    @Test
    public void parsesGoogleMapsUrlsAndShortlinks() {
        DestinationQueue.Destination placeUrl = DestinationQueue.parseSharedText(
                "https://www.google.com/maps/place/Helsinki+Central+Station/@60.171872,24.941427,17z/data=!3m1!4b1!4m6!3m5!1s0x0:0x0!8m2!3d60.1719!4d24.9414",
                null);
        assertTrue(placeUrl.hasCoords);
        assertEquals("Helsinki Central Station", placeUrl.name);
        assertEquals(60.1719, placeUrl.lat, 0.0001);
        assertEquals(24.9414, placeUrl.lon, 0.0001);

        DestinationQueue.Destination qCoords = DestinationQueue.parseSharedText(
                "Check out Café Regatta\nhttps://maps.google.com/?q=60.1800,24.9120", null);
        assertTrue(qCoords.hasCoords);
        assertEquals("Check out Café Regatta", qCoords.name);
        assertEquals(60.1800, qCoords.lat, 0.0001);
        assertEquals(24.9120, qCoords.lon, 0.0001);

        DestinationQueue.Destination dirUrl = DestinationQueue.parseSharedText(
                "https://www.google.com/maps/dir/?api=1&destination=Tampere+Cathedral", null);
        assertFalse(dirUrl.hasCoords);
        assertEquals("Tampere Cathedral", dirUrl.query);
        assertEquals("Tampere Cathedral", dirUrl.name);

        assertTrue(DestinationQueue.isShortMapsUrl("https://maps.app.goo.gl/abc123XYZ"));
        assertTrue(DestinationQueue.isShortMapsUrl("https://goo.gl/maps/xyz789"));
        assertFalse(DestinationQueue.isShortMapsUrl("https://www.google.com/maps/@60.17,24.94,15z"));
    }

    @Test
    public void parsesWazeUrlsAndPlainText() {
        DestinationQueue.Destination wazeCoords = DestinationQueue.parseSharedText(
                "https://waze.com/ul?ll=60.1699,24.9384&navigate=yes", "Kamppi");
        assertTrue(wazeCoords.hasCoords);
        assertEquals("Kamppi", wazeCoords.name);
        assertEquals(60.1699, wazeCoords.lat, 0.0001);
        assertEquals(24.9384, wazeCoords.lon, 0.0001);

        DestinationQueue.Destination wazeQuery = DestinationQueue.parseSharedText(
                "https://www.waze.com/ul?q=Helsinki+Airport", null);
        assertFalse(wazeQuery.hasCoords);
        assertEquals("Helsinki Airport", wazeQuery.query);
        assertEquals("Helsinki Airport", wazeQuery.name);

        DestinationQueue.Destination plain = DestinationQueue.parseSharedText(
                "Kauppatori, Helsinki", null);
        assertFalse(plain.hasCoords);
        assertEquals("Kauppatori, Helsinki", plain.query);
        assertEquals("Kauppatori, Helsinki", plain.name);
    }

    @Test
    public void queueEnqueuePendingAndAckLifecycle() {
        DestinationQueue queue = DestinationQueue.inMemory();
        DestinationQueue.Destination d1 = queue.enqueue(
                new DestinationQueue.Destination("id-1", "Kamppi", "Kamppi", 60.169, 24.933, true, "", 1000L));
        DestinationQueue.Destination d2 = queue.enqueue(
                new DestinationQueue.Destination("id-2", "Pasila", "Pasila", 60.199, 24.933, true, "", 2000L));

        List<DestinationQueue.Destination> pending = queue.getPending();
        assertEquals(2, pending.size());
        assertEquals(d1.id, pending.get(0).id);
        assertEquals(d2.id, pending.get(1).id);

        JsonObject json = queue.toPendingJson();
        assertTrue(json.get("ok").getAsBoolean());
        JsonArray arr = json.getAsJsonArray("pending");
        assertEquals(2, arr.size());

        assertTrue(queue.ack("id-1"));
        assertFalse(queue.ack("id-1"));
        assertEquals(1, queue.getPending().size());
        assertEquals("id-2", queue.getPending().get(0).id);
    }
}
