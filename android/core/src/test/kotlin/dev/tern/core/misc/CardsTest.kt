package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardsTest {
    @Test
    fun flightReservation() {
        val html = """<html><head><SCRIPT type="application/ld+json">
        {"@context":"http://schema.org","@type":"FlightReservation","reservationNumber":"RXJ34P",
         "reservationStatus":"http://schema.org/ReservationConfirmed",
         "reservationFor":{"@type":"Flight","flightNumber":"1234","airline":{"@type":"Airline","name":"KLM","iataCode":"KL"},
           "departureAirport":{"@type":"Airport","name":"Amsterdam Schiphol","iataCode":"AMS"},"departureTime":"2027-03-04T08:10:00+01:00",
           "arrivalAirport":{"@type":"Airport","name":"Barcelona","iataCode":"BCN"},"arrivalTime":"2027-03-04T10:25:00+01:00"}}
        </script></head><body>Your trip</body></html>"""
        val cards = smartCards(html)
        assertEquals(
            listOf(
                SmartCard(
                    kind = CardKind.FLIGHT,
                    title = "KL 1234",
                    provider = "KLM",
                    from = "Amsterdam Schiphol (AMS)",
                    to = "Barcelona (BCN)",
                    start = "2027-03-04T08:10:00+01:00",
                    end = "2027-03-04T10:25:00+01:00",
                    reference = "RXJ34P",
                    status = "ReservationConfirmed",
                ),
            ),
            cards,
        )
    }

    @Test
    fun parcelsHotelsAndGraphs() {
        val html = """<script type="application/ld+json">{"@context":"https://schema.org","@graph":[
          {"@type":"Order","orderNumber":"9","orderDelivery":{"@type":"ParcelDelivery","trackingNumber":"3SABC123",
            "trackingUrl":"https://track.example/3SABC123","carrier":{"name":"PostNL"},"deliveryStatus":"http://schema.org/OrderInTransit",
            "expectedArrivalUntil":"2027-01-10"}},
          {"@type":"LodgingReservation","reservationNumber":"55","checkinTime":"2027-05-01T15:00:00","checkoutTime":"2027-05-03T11:00:00",
            "reservationFor":{"@type":"LodgingBusiness","name":"Hotel De Kas","address":{"streetAddress":"Kamerlingh Onneslaan 3","addressLocality":"Amsterdam"}}}
        ]}</script>
        <script type="application/ld+json">{"@type":"ParcelDelivery","trackingUrl":"javascript:alert(1)","trackingNumber":"X"}</script>
        <script>var notJson = 1;</script>"""
        val cards = smartCards(html)
        assertEquals(3, cards.size)
        assertEquals(CardKind.PARCEL, cards[0].kind)
        assertEquals("https://track.example/3SABC123", cards[0].trackingUrl)
        assertEquals("PostNL", cards[0].provider)
        assertEquals("OrderInTransit", cards[0].status)
        assertEquals(CardKind.HOTEL, cards[1].kind)
        assertEquals("Kamerlingh Onneslaan 3, Amsterdam", cards[1].location)
        assertEquals("2027-05-01T15:00:00", cards[1].start)
        // A non-https link is dropped.
        assertNull(cards[2].trackingUrl)
    }

    @Test
    fun brokenOrMissingDataGivesNothing() {
        assertTrue(smartCards("<p>no data</p>").isEmpty())
        assertTrue(smartCards("""<script type="application/ld+json">{not json</script>""").isEmpty())
        assertTrue(smartCards("""<script type="application/ld+json">{"@type":"Person","name":"x"}</script>""").isEmpty())
        assertTrue(smartCards("""<script type="application/ld+json">{"@type":"Event"}</script>""").isEmpty())
    }
}
