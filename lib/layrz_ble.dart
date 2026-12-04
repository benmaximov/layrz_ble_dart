library layrz_ble;

import 'dart:typed_data';

import 'package:layrz_ble/src/ble.dart';
import 'package:layrz_ble/src/types.dart';
import 'src/platform_interface.dart';

export 'src/platform_interface.dart';
export 'src/method_channel.dart';
export 'src/types.dart';

export 'package:layrz_ble/src/ble.dart'
    show
        BleDevice,
        BleService,
        BleCharacteristic,
        BleProperty,
        BleManufacturerData,
        BleServiceData;

export 'platforms/stub.dart' if (dart.library.io) 'platforms/linux.dart';

class LayrzBle {
  /// [onScan] is a stream of BLE devices detected during a scan.
  Stream<BleDevice> get onScan => LayrzBlePlatform.instance.onScan;

  /// [onEvent] is a stream of BLE events.
  Stream<BleEvent> get onEvent => LayrzBlePlatform.instance.onEvent;

  /// [onNotify] is a stream of BLE notifications.
  /// To add a new notification listener, use [startNotify] method.
  /// This stream will emit the raw bytes of the notification.
  Stream<BleCharacteristicNotification> get onNotify =>
      LayrzBlePlatform.instance.onNotify;

  /// [startScan] starts scanning for BLE devices.
  ///
  /// To get the results, you need to set a callback function using
  /// [onScanResult].
  Future<bool?> startScan({
    /// [macAddress] is the MAC address or UUID of the device to scan.
    /// If this value is not provided, the scan will search for all devices.
    ///
    /// On Web platform, this property is ignored.
    String? macAddress,

    /// [servicesUuids] is a list of service UUIDs to filter the services to
    /// be discovered.
    /// This property is only working on Web, other platforms will be ignored.
    List<String>? servicesUuids,

    /// [scanMode] is the Android scan mode: 0 = low power, 1 = balanced,
    /// 2 = low latency; default balanced. Ignored on other platforms.
    int? scanMode,

    /// Android only: report only advertisements with service data for one of
    /// [serviceDataUuids] (16-bit, e.g. 0xFCD2) or manufacturer data from
    /// one of [manufacturerIds] (e.g. 0x0BA9). Filtering is done by the
    /// Bluetooth controller, so unrelated devices cost nothing. Both empty or
    /// null = no filter.
    List<int>? serviceDataUuids,
    List<int>? manufacturerIds,
  }) => LayrzBlePlatform.instance.startScan(
    macAddress: macAddress,
    servicesUuids: servicesUuids,
    scanMode: scanMode,
    serviceDataUuids: serviceDataUuids,
    manufacturerIds: manufacturerIds,
  );

  /// [stopScan] stops scanning for BLE devices.
  ///
  /// This method will stop the streaming of BLE devices.
  Future<bool?> stopScan() => LayrzBlePlatform.instance.stopScan();

  /// [checkCapabilities] checks if the device supports BLE.
  Future<BleCapabilities> checkCapabilities() =>
      LayrzBlePlatform.instance.checkCapabilities();

  /// [setMtu] sets the MTU size for the BLE connection.
  /// The MTU size is the maximum number of bytes that can be sent in a
  /// single packet, also, MTU means
  /// Maximum Transmission Unit and it is the maximum size of a packet that
  /// can be sent in a single transmission.
  ///
  /// The return value is the new MTU size, after a negotion with
  /// the peripheral.
  Future<int?> setMtu({required int newMtu}) =>
      LayrzBlePlatform.instance.setMtu(newMtu: newMtu);

  /// [requestHighPriority] asks for a short connection interval, which speeds
  /// up bulk transfers such as OTA. Android only; elsewhere returns `false`.
  Future<bool> requestHighPriority() =>
      LayrzBlePlatform.instance.requestHighPriority();

  /// [connect] connects to a BLE device.
  Future<bool?> connect({required String macAddress}) =>
      LayrzBlePlatform.instance.connect(macAddress: macAddress);

  /// [disconnect] disconnects from any connected BLE device.
  Future<bool?> disconnect() => LayrzBlePlatform.instance.disconnect();

  /// [passkeyRequest] is called when pairing needs a passkey/PIN entered on
  /// this side (Linux only; Android/iOS show a system dialog).
  /// Return the code, or null to cancel.
  set passkeyRequest(Future<String?> Function(String macAddress)? cb) =>
      LayrzBlePlatform.instance.passkeyRequest = cb;

  /// [connect] pairs to a BLE device.
  Future<bool?> pair({required String macAddress}) =>
      LayrzBlePlatform.instance.pair(macAddress: macAddress);

  /// [connect] unpairs to a BLE device.
  Future<bool?> unpair({required String macAddress}) =>
      LayrzBlePlatform.instance.unpair(macAddress: macAddress);

  /// [connect] connects to a BLE device.
  Future<bool?> isBonded({required String macAddress}) =>
      LayrzBlePlatform.instance.isBonded(macAddress: macAddress);

  /// [discoverServices] discovers the services of a BLE device.
  Future<List<BleService>?> discoverServices({
    /// [timeout] is the duration to wait for the services to be discovered.
    Duration timeout = const Duration(seconds: 30),
  }) => LayrzBlePlatform.instance.discoverServices(timeout: timeout);

  /// [writeCharacteristic] sends a payload to a BLE characteristic.
  ///
  /// The return value is `true` if the payload was sent successfully.
  Future<int> writeCharacteristic({
    required String serviceUuid,
    required String characteristicUuid,
    required Uint8List payload,
    Duration timeout = const Duration(seconds: 30),
    required bool withResponse,
  }) => LayrzBlePlatform.instance.writeCharacteristic(
    serviceUuid: serviceUuid,
    characteristicUuid: characteristicUuid,
    payload: payload,
    timeout: timeout,
    withResponse: withResponse,
  );

  /// [readCharacteristic] reads the value of a BLE characteristic.
  /// The return value is the raw bytes of the characteristic.
  ///
  /// If the characteristic is not readable, this method will return `null`.
  Future<Uint8List?> readCharacteristic({
    required String serviceUuid,
    required String characteristicUuid,
  }) => LayrzBlePlatform.instance.readCharacteristic(
    serviceUuid: serviceUuid,
    characteristicUuid: characteristicUuid,
  );

  /// [startNotify] starts listening to notifications from a
  /// BLE characteristic. To stop listening, use [stopNotify] method and
  /// to get the notifications, use [onNotify] stream.
  Future<bool?> startNotify({
    required String serviceUuid,
    required String characteristicUuid,
  }) => LayrzBlePlatform.instance.startNotify(
    serviceUuid: serviceUuid,
    characteristicUuid: characteristicUuid,
  );

  /// [stopNotify] stops listening to notifications from a BLE characteristic.
  Future<bool?> stopNotify({
    required String serviceUuid,
    required String characteristicUuid,
  }) => LayrzBlePlatform.instance.stopNotify(
    serviceUuid: serviceUuid,
    characteristicUuid: characteristicUuid,
  );
}
