package gy.pig.spark

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How operator stream messages become [SparkEvent]s, following the reference SDK's
 * `handleStreamEvent`. Ported from the Swift SDK's `EventStreamTests.swift`.
 */
class EventStreamTests {
    internal companion object {
        val wallet = byteArrayOf(0x02) + bytes(0x11, 32)
        val other = byteArrayOf(0x03) + bytes(0x22, 32)
        val network: Spark.Network = Spark.Network.MAINNET

        /**
         * A 10-sat transfer whose one leaf is attributed to the sender's and the recipient's edges,
         * inside a transfer the operators value at 25 (a co-receiver's leaf is projected away).
         */
        fun transferMessage(
            receiver: Boolean,
            type: Spark.TransferType,
            from: ByteArray = other,
            to: ByteArray = wallet,
            network: Spark.Network = this.network,
            leaves: Boolean = true,
        ): Spark.SubscribeToEventsResponse {
            val transfer = Spark.Transfer.newBuilder()
                .setId("0199a8f0-0000-7000-8000-000000000001")
                .setType(type)
                .setStatus(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED)
                .setNetwork(network)
                .setSenderIdentityPublicKey(from.toByteString())
                .setReceiverIdentityPublicKey(to.toByteString())
                .setTotalValue(25)
                .addSenders(Spark.TransferSender.newBuilder().setId("sid").setIdentityPublicKey(from.toByteString()))
                .addReceivers(Spark.TransferReceiver.newBuilder().setId("rid").setIdentityPublicKey(to.toByteString()))
            if (leaves) {
                transfer.addLeaves(
                    Spark.TransferLeaf.newBuilder()
                        .setLeaf(Spark.TreeNode.newBuilder().setId("leaf").setValue(10))
                        .setTransferSenderId("sid")
                        .setTransferReceiverId("rid"),
                )
            }
            val event = Spark.TransferEvent.newBuilder().setTransfer(transfer).build()
            val message = Spark.SubscribeToEventsResponse.newBuilder()
            if (receiver) message.receiverTransfer = event else message.senderTransfer = event
            return message.build()
        }
    }

    private fun map(message: Spark.SubscribeToEventsResponse): SparkEvent? = mapEvent(message, wallet = wallet, network = network)

    private fun depositMessage(status: String, depositNetwork: Spark.Network = network): Spark.SubscribeToEventsResponse =
        Spark.SubscribeToEventsResponse.newBuilder()
            .setDeposit(Spark.DepositEvent.newBuilder().setDeposit(Spark.TreeNode.newBuilder().setTreeId("tree").setStatus(status).setNetwork(depositNetwork)))
            .build()

    @Test
    fun aPaymentToTheWalletIsReportedWithWhatItReceivedItsOwnSwapsCounterTransfersAndSelfTransfersAreNot() {
        for (type in listOf(Spark.TransferType.TRANSFER, Spark.TransferType.PREIMAGE_SWAP, Spark.TransferType.UTXO_SWAP)) {
            val event = map(transferMessage(receiver = true, type = type))
            assertTrue("$type", event is SparkEvent.TransferReceived)
            val transfer = (event as SparkEvent.TransferReceived).transfer
            assertEquals(10L, transfer.valueReceivedSats)
            assertEquals(0L, transfer.valueSentSats)
            assertEquals(25L, transfer.wholeTransferSats)
            assertEquals(SparkNetwork.MAINNET, transfer.network)
        }
        for (type in listOf(Spark.TransferType.COUNTER_SWAP, Spark.TransferType.COUNTER_SWAP_V3)) {
            assertNull("$type", map(transferMessage(receiver = true, type = type)))
        }
        assertNull(map(transferMessage(receiver = true, type = Spark.TransferType.TRANSFER, from = wallet, to = wallet)))
    }

    @Test
    fun aPaymentOnAnotherNetworkIsNeverReportedTheOperatorsServeBothUnderTheSameKeys() {
        for (network in listOf(Spark.Network.REGTEST, Spark.Network.UNSPECIFIED, Spark.Network.TESTNET)) {
            assertNull("$network", map(transferMessage(receiver = true, type = Spark.TransferType.TRANSFER, network = network)))
        }
        // The wallet's own sends cannot be forged by someone else; they report their network.
        val regtestSend = transferMessage(receiver = false, type = Spark.TransferType.TRANSFER, from = wallet, to = other, network = Spark.Network.REGTEST)
        val sent = map(regtestSend) as? SparkEvent.TransferSent ?: throw AssertionError("a send on another network was not reported")
        assertEquals(SparkNetwork.REGTEST, sent.transfer.network)
    }

    @Test
    fun outgoingTransfersAreReportedWithTheirStatusAndWhatTheWalletSentSwapsIncluded() {
        for (type in listOf(Spark.TransferType.TRANSFER, Spark.TransferType.PRIMARY_SWAP_V3)) {
            val event = map(transferMessage(receiver = false, type = type, from = wallet, to = other))
            assertTrue("$type", event is SparkEvent.TransferSent)
            val transfer = (event as SparkEvent.TransferSent).transfer
            assertEquals(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED.toString(), transfer.status)
            assertEquals(10L, transfer.valueSentSats)
            assertEquals(0L, transfer.valueReceivedSats)
        }
    }

    @Test
    fun aDepositIsReportedOnceItsLeafIsAvailableConnectionEventsPassThrough() {
        assertEquals(SparkEvent.DepositConfirmed("tree"), map(depositMessage("AVAILABLE")))
        assertEquals(SparkEvent.DepositConfirmed("tree"), map(depositMessage("AVAILABLE", depositNetwork = Spark.Network.UNSPECIFIED)))
        assertNull(map(depositMessage("CREATING")))
        for (otherNetwork in listOf(Spark.Network.REGTEST, Spark.Network.TESTNET)) {
            assertNull("$otherNetwork", map(depositMessage("AVAILABLE", depositNetwork = otherNetwork)))
        }
        val connected = Spark.SubscribeToEventsResponse.newBuilder().setConnected(Spark.ConnectedEvent.getDefaultInstance()).build()
        assertEquals(SparkEvent.Connected, map(connected))
        assertNull(map(Spark.SubscribeToEventsResponse.getDefaultInstance()))
        val heartbeat = Spark.SubscribeToEventsResponse.newBuilder().setHeartbeat(Spark.HeartbeatEvent.getDefaultInstance()).build()
        assertNull(map(heartbeat))
    }
}

/**
 * The event stream's connection handling against a local operator stand-in, whose subscription
 * sends `connected` and then ends (or stays silent).
 */
class EventStreamConnectionTests {
    internal companion object {
        /** Events up to and including the [count]-th [SparkEvent.Connected]; stops collecting there. */
        suspend fun eventsUntilConnection(flow: Flow<SparkEvent>, count: Int): List<SparkEvent> {
            var connections = 0
            return flow.transformWhile { event ->
                emit(event)
                !(event is SparkEvent.Connected && ++connections == count)
            }.toList()
        }
    }

    @Test
    fun attemptsBackOffFrom1SecondDoublingTo15AsTheReferenceSdksStreamDoes() {
        assertEquals(listOf(1, 1, 2, 4, 8, 15, 15, 15).map { it.seconds }, (0..7).map { eventStreamBackoff(it) })
    }

    @Test(timeout = 60_000)
    fun anEndedSubscriptionIsResumedAndEveryConnectionClaimsThePendingTransfers() = runBlocking {
        val state = FakeOperatorState { false }
        val events = withFakeOperator(state) { wallet -> eventsUntilConnection(wallet.subscribeToEvents(), count = 2) }
        assertEquals(3, events.size)
        assertEquals(SparkEvent.Connected, events[0])
        val reconnecting = events[1] as SparkEvent.Reconnecting
        assertEquals(1, reconnecting.attempt)
        assertEquals(1.seconds, reconnecting.retryIn)
        assertTrue(reconnecting.reason, reconnecting.reason.contains("ended"))
        assertEquals(SparkEvent.Connected, events[2])
        assertEquals(listOf("subscribe_to_events", "query_pending_transfers", "subscribe_to_events"), state.methods.take(3))
    }

    @Test(timeout = 60_000)
    fun aPaymentTheStreamCannotClaimOrOneOnAnotherNetworkIsNotReportedSendsAre() = runBlocking {
        val state = FakeOperatorState { false }
        val sender = byteArrayOf(0x03) + bytes(0x22, 32)
        val events = withFakeOperator(state) { wallet ->
            val me = wallet.signer.identityPublicKey
            // A mainnet payment to this regtest wallet's key, and a regtest payment whose claim
            // fails (it carries no leaves to claim).
            val otherNetwork = EventStreamTests.transferMessage(
                receiver = true,
                type = Spark.TransferType.TRANSFER,
                from = sender,
                to = me,
                network = Spark.Network.MAINNET,
            )
            val unclaimable = EventStreamTests.transferMessage(
                receiver = true,
                type = Spark.TransferType.TRANSFER,
                from = sender,
                to = me,
                network = Spark.Network.REGTEST,
                leaves = false,
            )
            val sent = EventStreamTests.transferMessage(
                receiver = false,
                type = Spark.TransferType.TRANSFER,
                from = me,
                to = sender,
                network = Spark.Network.REGTEST,
            )
            state.subscription = FakeOperatorState.Subscription.Messages(listOf(otherNetwork, unclaimable, sent))
            eventsUntilConnection(wallet.subscribeToEvents(), count = 2)
        }
        assertEquals("expected connected, transferSent, reconnecting, connected; got $events", 4, events.size)
        assertEquals(SparkEvent.Connected, events[0])
        val sentEvent = events[1] as? SparkEvent.TransferSent ?: throw AssertionError("expected transferSent; got $events")
        assertEquals(10L, sentEvent.transfer.valueSentSats)
        assertTrue("$events", events[2] is SparkEvent.Reconnecting)
        assertEquals(SparkEvent.Connected, events[3])
    }

    @Test(timeout = 60_000)
    fun closingTheWalletEndsItsEventStreamsAndRefusesNewOnesUntilStart() = runBlocking<Unit> {
        val state = FakeOperatorState { false }
        state.subscription = FakeOperatorState.Subscription.Silence
        withFakeOperator(state) { wallet ->
            coroutineScope {
                val collected = async { wallet.subscribeToEvents().toList() }
                launch {
                    // Close once the stream is up.
                    while (!state.methods.contains("subscribe_to_events")) delay(10)
                    delay(100)
                    wallet.close()
                }
                val events = withTimeoutOrNull(10_000) { collected.await() }
                // The collection ended normally after close(), without an exception.
                assertEquals(listOf(SparkEvent.Connected), events)
            }
            expectSparkErrorSuspending { wallet.subscribeToEvents() }
        }
    }

    @Test(timeout = 60_000)
    fun startAfterCloseAcceptsEventStreamsAgainAsAHostAppCyclesTheWalletAroundBackgrounding() = runBlocking<Unit> {
        val state = FakeOperatorState { false }
        state.subscription = FakeOperatorState.Subscription.Silence
        withFakeOperator(state) { wallet ->
            coroutineScope {
                val first = async { wallet.subscribeToEvents().toList() }
                while (!state.methods.contains("subscribe_to_events")) delay(10)
                delay(100)
                wallet.close()
                // The stream close() ended stays ended.
                assertEquals(listOf(SparkEvent.Connected), withTimeoutOrNull(10_000) { first.await() })
            }
            wallet.start()
            assertEquals(SparkEvent.Connected, withTimeoutOrNull(10_000) { wallet.subscribeToEvents().first() })
        }
    }

    @Test(timeout = 60_000)
    fun aSubscriptionThatGoesSilentAfterSendingHeartbeatsIsDroppedAndResubscribed() = runBlocking {
        val state = FakeOperatorState { false }
        state.subscription = FakeOperatorState.Subscription.HeartbeatThenSilence
        val events = withFakeOperator(state) { wallet ->
            eventsUntilConnection(wallet.subscribeToEvents(heartbeatTimeout = 300.milliseconds), count = 2)
        }
        assertEquals(3, events.size)
        assertEquals(SparkEvent.Connected, events[0])
        val reconnecting = events[1] as SparkEvent.Reconnecting
        assertEquals(1, reconnecting.attempt)
        assertTrue(reconnecting.reason, reconnecting.reason.contains("heartbeat"))
        assertEquals(SparkEvent.Connected, events[2])
    }

    @Test(timeout = 60_000)
    fun aQuietSubscriptionThatNeverSentAHeartbeatIsKept() = runBlocking {
        val state = FakeOperatorState { false }
        state.subscription = FakeOperatorState.Subscription.Silence
        val events = mutableListOf<SparkEvent>()
        withFakeOperator(state) { wallet ->
            withTimeoutOrNull(1_000) {
                wallet.subscribeToEvents(heartbeatTimeout = 200.milliseconds).collect { events.add(it) }
            }
        }
        assertEquals(listOf(SparkEvent.Connected), events)
    }

    @Test
    fun theWatchdogArmsOnAHeartbeatAndPausesWhileAnEventIsHandled() = runBlocking {
        suspend fun fires(activity: EventStreamActivity, withinMs: Long): Boolean = withTimeoutOrNull(withinMs) { activity.silence(100.milliseconds) } != null

        val unarmed = EventStreamActivity()
        unarmed.received(heartbeat = false)
        unarmed.handled()
        assertFalse(fires(unarmed, withinMs = 400))

        val armed = EventStreamActivity()
        armed.received(heartbeat = true)
        armed.handled()
        assertTrue(fires(armed, withinMs = 5_000))

        val busy = EventStreamActivity()
        busy.received(heartbeat = true)
        assertFalse(fires(busy, withinMs = 400))
    }

    @Test(timeout = 60_000)
    fun aRejectedSubscriptionIsReissuedWithAFreshToken() = runBlocking {
        // Unlike grpc-swift, where the stream reconnects, the Kotlin interceptor re-issues the
        // subscription itself: the first thing the collector sees is the connection.
        val state = FakeOperatorState(rejection = FakeOperatorState.Rejection.BEFORE_HEADERS) { it == "session-1" }
        val first = withFakeOperator(state) { wallet -> wallet.subscribeToEvents().first() }
        assertEquals(SparkEvent.Connected, first)
        assertEquals(listOf("session-1", "session-2"), state.issuedTokens)
        assertEquals(listOf("subscribe_to_events Bearer session-1", "subscribe_to_events Bearer session-2"), state.calls.take(2))
    }
}
