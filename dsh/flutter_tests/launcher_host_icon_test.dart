import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:dsh_app/state/app_icon_state.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('dsh/launcher_icon');
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test('a reading icon leaves all four DSH choices available', () async {
    messenger.setMockMethodCallHandler(channel, (call) async => {'current': null, 'hostIcon': true});
    final state = await const LauncherIconChannel().state();
    expect(state, isNotNull);
    expect(state!.current, isNull);
  });

  test('an unknown platform value still signals failure', () async {
    messenger.setMockMethodCallHandler(channel, (call) async => {'current': 'unknown'});
    expect(await const LauncherIconChannel().state(), isNull);
  });

  test('mist can be selected from the reading icon', () async {
    String? current;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'set') current = (call.arguments as Map)['id'] as String;
      return {'current': current, 'hostIcon': current == null};
    });
    final container = ProviderContainer();
    addTearDown(container.dispose);
    expect((await container.read(appIconProvider.future)).current, isNull);
    expect(await container.read(appIconProvider.notifier).select(AppIcon.mist), isTrue);
    expect(container.read(appIconProvider).value!.current, AppIcon.mist);
  });

  test('failed switch restores the reading icon and reports failure', () async {
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'set') throw PlatformException(code: 'failed');
      return {'current': null, 'hostIcon': true};
    });
    final container = ProviderContainer();
    addTearDown(container.dispose);
    await container.read(appIconProvider.future);
    expect(await container.read(appIconProvider.notifier).select(AppIcon.mist), isFalse);
    expect(container.read(appIconProvider).value!.current, isNull);
  });

  testWidgets('returning from reading settings refreshes the actual icon', (tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    String? current = 'night';
    messenger.setMockMethodCallHandler(channel, (call) async => {'current': current, 'hostIcon': current == null});
    final container = ProviderContainer();
    addTearDown(container.dispose);
    expect((await container.read(appIconProvider.future)).current, AppIcon.night);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    current = null;
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    expect(container.read(appIconProvider).value!.current, isNull);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    current = 'ink';
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    expect(container.read(appIconProvider).value!.current, AppIcon.ink);
  });

  testWidgets('a resume refresh cannot overwrite a later pending choice', (tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    final refresh = Completer<Map<String, Object?>>();
    final switched = Completer<Map<String, Object?>>();
    var reads = 0;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'set') return switched.future;
      if (++reads == 1) return {'current': 'night'};
      return refresh.future;
    });
    final container = ProviderContainer();
    addTearDown(container.dispose);
    await container.read(appIconProvider.future);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    final selected = container.read(appIconProvider.notifier).select(AppIcon.ink);
    refresh.complete({'current': null, 'hostIcon': true});
    await tester.pump();
    expect(container.read(appIconProvider).value!.current, AppIcon.ink);
    switched.complete({'current': 'ink'});
    await tester.pump();
    expect(await selected, isTrue);
    expect(container.read(appIconProvider).value!.current, AppIcon.ink);
  });

  testWidgets('disposing the provider removes its lifecycle listener', (tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    var reads = 0;
    messenger.setMockMethodCallHandler(channel, (call) async {
      reads++;
      return {'current': 'mist'};
    });
    final container = ProviderContainer();
    await container.read(appIconProvider.future);
    container.dispose();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    expect(reads, 1);
  });

}
