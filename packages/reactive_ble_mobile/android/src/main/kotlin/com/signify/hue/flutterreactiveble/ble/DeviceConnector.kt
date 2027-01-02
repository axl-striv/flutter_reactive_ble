package com.signify.hue.flutterreactiveble.ble

import androidx.annotation.VisibleForTesting
import com.polidea.rxandroidble2.RxBleConnection
import com.polidea.rxandroidble2.RxBleCustomOperation
import com.polidea.rxandroidble2.RxBleDevice
import com.polidea.rxandroidble2.exceptions.BleAlreadyConnectedException
import com.polidea.rxandroidble2.exceptions.BleDisconnectedException
import com.polidea.rxandroidble2.exceptions.BleGattException
import com.signify.hue.flutterreactiveble.model.ConnectionState
import com.signify.hue.flutterreactiveble.model.toConnectionState
import com.signify.hue.flutterreactiveble.utils.Duration
import io.reactivex.Completable
import io.reactivex.Observable
import io.reactivex.Single
import io.reactivex.disposables.Disposable
import io.reactivex.functions.Function
import io.reactivex.subjects.BehaviorSubject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class DeviceConnector(
    private val device: RxBleDevice,
    private val connectionTimeout: Duration,
    private val updateListeners: (event: ConnectionEvent) -> Unit,
    private val connectionQueue: ConnectionQueue,
) {
    // Capture the owner before any Rx or Flutter queue can delay its events.
    val attemptId = nextAttemptId.incrementAndGet()

    companion object {
        private val nextAttemptId = AtomicLong()
        private const val minTimeMsBeforeDisconnectingIsAllowed = 200L
        private const val delayMsAfterClearingCache = 300L
        private const val releaseRetryDelayMs = 50L

        // Longer than the delayed release in disconnectDevice.
        private const val releaseRetries = 20
    }

    private val connectDeviceSubject = BehaviorSubject.create<EstablishConnectionResult>()

    private var timestampEstablishConnection: Long = 0
    private val disconnectRequested = AtomicBoolean(false)
    private val terminalPublished = AtomicBoolean(false)

    // Kept on the connector: connectors are shared by every client instance.
    internal var openedByConnect = false

    internal val hasEnded: Boolean
        get() = terminalPublished.get()

    private fun publishUpdate(update: ConnectionUpdate) {
        val isTerminal = update is ConnectionUpdateError ||
            (update is ConnectionUpdateSuccess && update.connectionState == ConnectionState.DISCONNECTED.code)
        if (isTerminal) {
            if (!terminalPublished.compareAndSet(false, true)) return
        } else if (terminalPublished.get()) {
            return
        }
        updateListeners(ConnectionEvent(attemptId, update))
    }

    @VisibleForTesting
    internal var connectionDisposable: Disposable? = null

    private val lazyConnection =
        lazy {
            connectionDisposable = establishConnection(device)
            connectDeviceSubject
        }

    private val currentConnection: EstablishConnectionResult?
        get() = if (lazyConnection.isInitialized()) connection.value else null

    internal val connection by lazyConnection

    private val connectionStatusUpdatesLazy = lazy {
        val states = device.observeConnectionStateChanges()
        // Once establishConnection has succeeded, a stale synchronous
        // DISCONNECTED snapshot must not terminate the live attempt.
        val initialState = device.connectionState
        (if (initialState == RxBleConnection.RxBleConnectionState.DISCONNECTED) states else states.startWith(initialState))
            .map<ConnectionUpdate> { ConnectionUpdateSuccess(device.macAddress, it.toConnectionState().code) }
            .onErrorReturn {
                ConnectionUpdateError(
                    device.macAddress,
                    it.message
                        ?: "Unknown error",
                )
            }
            .subscribe {
                if (!disconnectRequested.get()) publishUpdate(it)
            }
    }
    private val connectionStatusUpdates by connectionStatusUpdatesLazy

    internal fun disconnectDevice(deviceId: String) {
        if (!disconnectRequested.compareAndSet(false, true)) return
        val diff = System.currentTimeMillis() - timestampEstablishConnection
        // Publish the terminal state once, before a new attempt can start.
        // Delaying this event would let it terminate a newer connection.
        sendDisconnectedUpdate(deviceId)
        // A cancelled pending attempt must not leave the queue blocked.
        connectionQueue.removeFromQueue(device.macAddress)

        /*
        in order to prevent Android from ignoring disconnects we add a delay when we try to
        disconnect to quickly after establishing connection. https://issuetracker.google.com/issues/37121223
         */
        if (diff < DeviceConnector.Companion.minTimeMsBeforeDisconnectingIsAllowed) {
            Single.timer(DeviceConnector.Companion.minTimeMsBeforeDisconnectingIsAllowed - diff, TimeUnit.MILLISECONDS)
                .doFinally {
                    disposeSubscriptions()
                }.subscribe()
        } else {
            disposeSubscriptions()
        }
    }

    private fun sendDisconnectedUpdate(deviceId: String) {
        publishUpdate(ConnectionUpdateSuccess(deviceId, ConnectionState.DISCONNECTED.code))
    }

    private fun disposeSubscriptions() {
        connectionDisposable?.dispose()
        connectDeviceSubject.onComplete()
        if (connectionStatusUpdatesLazy.isInitialized()) connectionStatusUpdates.dispose()
    }

    // RxAndroidBle keeps the HCI/GATT disconnect status in a dedicated field
    // (BleDisconnectedException.state / BleGattException.status), NOT in the
    // throwable message. Surface it as `status=0xNN` so Dart consumers can route
    // on the real reason — 0x05 auth failure (stale bond → re-pair), 0x13 remote
    // termination, 0x08 supervision timeout, 0x1a out-of-range — instead of
    // collapsing every disconnect to an unclassifiable "Unknown error".
    private fun errorMessageWithStatus(error: Throwable): String {
        val base = error.message ?: "Unknown error"
        val status: Int =
            when (error) {
                is BleDisconnectedException -> error.state
                is BleGattException -> error.status
                else -> return base
            }
        if (status < 0) return base
        return "%s status=0x%02x".format(base, status)
    }

    private fun establishConnection(rxBleDevice: RxBleDevice): Disposable {
        val deviceId = rxBleDevice.macAddress

        val shouldNotTimeout = connectionTimeout.value <= 0L
        connectionQueue.addToQueue(deviceId)
        publishUpdate(ConnectionUpdateSuccess(deviceId, ConnectionState.CONNECTING.code))

        return waitUntilFirstOfQueue(deviceId)
            .switchMap { queue ->
                if (!queue.contains(deviceId)) {
                    Observable.just(
                        EstablishConnectionFailure(
                            deviceId,
                            "Device is not in queue",
                        ),
                    )
                } else {
                    connectDevice(rxBleDevice, shouldNotTimeout)
                }
            }
            .onErrorReturn { error ->
                EstablishConnectionFailure(
                    rxBleDevice.macAddress,
                    errorMessageWithStatus(error),
                )
            }
            .doOnNext {
                if (disconnectRequested.get()) return@doOnNext
                // A failed attempt has no live connection to observe. Starting
                // the status stream here would emit a second disconnected event.
                if (it is EstablishedConnection) {
                    connectionStatusUpdates
                    timestampEstablishConnection = System.currentTimeMillis()
                }
                connectionQueue.removeFromQueue(deviceId)
                if (it is EstablishConnectionFailure) {
                    publishUpdate(ConnectionUpdateError(deviceId, it.errorMessage))
                }
            }
            .doOnError {
                if (disconnectRequested.get()) return@doOnError
                connectionQueue.removeFromQueue(deviceId)
            }
            .subscribe(
                { connectDeviceSubject.onNext(it) },
                { throwable -> connectDeviceSubject.onError(throwable) },
            )
    }

    private fun connectDevice(
        rxBleDevice: RxBleDevice,
        shouldNotTimeout: Boolean,
    ): Observable<EstablishConnectionResult> {
        val connection = rxBleDevice.establishConnection(shouldNotTimeout)
            .retryWhen(::waitForReleasedLink)
            .map<EstablishConnectionResult> { EstablishedConnection(rxBleDevice.macAddress, it) }
        if (shouldNotTimeout) return connection
        // A timeout is a connection result, just like a reported GATT failure.
        // If disconnect has replaced the switchMap subscription, RxJava can drop
        // this stale result without sending an error to the global handler.
        return connection.timeout(
            Observable.timer(connectionTimeout.value, connectionTimeout.unit),
            Function<EstablishConnectionResult, Observable<Unit>> { Observable.never<Unit>() },
            Observable.just(EstablishConnectionFailure(rxBleDevice.macAddress, "Connection timed out")),
        )
    }

    // A link that is closed right after it came up is only released after a
    // short delay (see disconnectDevice). RxAndroidBle rejects a new connection
    // in that window, so wait for the release instead of failing this attempt.
    private fun waitForReleasedLink(errors: Observable<Throwable>): Observable<Long> {
        var retries = 0
        return errors.flatMap { error ->
            if (error is BleAlreadyConnectedException && retries++ < releaseRetries) {
                Observable.timer(releaseRetryDelayMs, TimeUnit.MILLISECONDS)
            } else {
                Observable.error(error)
            }
        }
    }

    internal fun clearGattCache(): Completable =
        currentConnection?.let { connection ->
            when (connection) {
                is EstablishedConnection -> clearGattCache(connection.rxConnection)
                is EstablishConnectionFailure -> Completable.error(Throwable(connection.errorMessage))
            }
        } ?: Completable.error(IllegalStateException("Connection is not established"))

    /**
     * Clear GATT attribute cache using an undocumented method `BluetoothGatt.refresh()`.
     *
     * May trigger the following warning in the system message log:
     *
     * https://android.googlesource.com/platform/frameworks/base/+/pie-release/config/hiddenapi-light-greylist.txt
     *
     *     Accessing hidden method Landroid/bluetooth/BluetoothGatt;->refresh()Z (light greylist, reflection)
     *
     * Known to work up to Android Q beta 2.
     */
    private fun clearGattCache(connection: RxBleConnection): Completable {
        val operation =
            RxBleCustomOperation<Unit> { bluetoothGatt, _, _ ->
                try {
                    val refreshMethod = bluetoothGatt.javaClass.getMethod("refresh")
                    val success = refreshMethod.invoke(bluetoothGatt) as Boolean
                    if (success) {
                        Observable.empty<Unit>()
                            .delay(DeviceConnector.Companion.delayMsAfterClearingCache, TimeUnit.MILLISECONDS)
                    } else {
                        val reason = "BluetoothGatt.refresh() returned false"
                        Observable.error(RuntimeException(reason))
                    }
                } catch (e: ReflectiveOperationException) {
                    Observable.error<Unit>(e)
                }
            }
        return connection.queue(operation).ignoreElements()
    }

    private fun waitUntilFirstOfQueue(deviceId: String) =
        connectionQueue.observeQueue()
            .filter { queue ->
                queue.firstOrNull() == deviceId || !queue.contains(deviceId)
            }
            .takeUntil { it.isEmpty() || it.first() == deviceId }

    /**
     * Reads the current RSSI value of the device
     */
    internal fun readRssi(): Single<Int> =
        currentConnection?.let { connection ->
            when (connection) {
                is EstablishedConnection -> connection.rxConnection.readRssi()
                is EstablishConnectionFailure -> Single.error(Throwable(connection.errorMessage))
            }
        } ?: Single.error(IllegalStateException("Connection is not established"))
}
