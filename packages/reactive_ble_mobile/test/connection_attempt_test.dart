import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reactive_ble_mobile/reactive_ble_mobile.dart';
import 'package:reactive_ble_mobile/src/generated/bledata.pb.dart' as pb;
import 'package:reactive_ble_platform_interface/reactive_ble_platform_interface.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = 'flutter_reactive_ble_connected_device';
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  test(
    'old Android events cannot end a new attempt on the same device',
    () async {
      var generation = 0;
      messenger
        ..setMockMethodCallHandler(
          const MethodChannel(channel),
          (_) async => null,
        )
        ..setMockMethodCallHandler(
          const MethodChannel('flutter_reactive_ble_method'),
          (call) async =>
              call.method == 'connectToDevice' ? ++generation : null,
        );
      final platform = const ReactiveBleMobilePlatformFactory().create();
      void emit(String id, int? attempt, DeviceConnectionState state) {
        final bytes = pb.DeviceInfo(
          id: id,
          connectionState: state.index,
          failure: state == DeviceConnectionState.disconnected
              ? pb.GenericFailure(code: 1, message: 'Timeout $attempt')
              : null,
        ).writeToBuffer();
        ui.channelBuffers.push(
          channel,
          const StandardMethodCodec().encodeSuccessEnvelope(
            attempt == null ? bytes : [attempt, bytes],
          ),
          (_) {},
        );
      }

      const disconnected = DeviceConnectionState.disconnected;
      await platform.connectToDevice('right', null, null).first;
      await platform.connectToDevice('left', null, null).first;
      await platform.disconnectDevice('left');
      emit('left', 2, disconnected); // buffered while there is no listener
      await platform.connectToDevice('left', null, null).first;
      final updates = <ConnectionStateUpdate>[];
      final sub = platform.connectionUpdateStream.listen(updates.add);
      await Future<void>.delayed(Duration.zero);
      emit('left', 3, DeviceConnectionState.connecting);
      emit('left', 2, disconnected); // already en route when the retry started
      emit('right', 1, disconnected);
      emit('left', 3, disconnected); // a real failure must still arrive
      emit('ios', null, DeviceConnectionState.connected);
      await Future<void>.delayed(Duration.zero);
      await sub.cancel();
      expect(updates[2].failure?.message, 'Timeout 3');
      expect(updates.map((u) => (u.deviceId, u.connectionState)), [
        ('left', DeviceConnectionState.connecting),
        ('right', disconnected),
        ('left', disconnected),
        ('ios', DeviceConnectionState.connected),
      ]);
    },
  );
}
