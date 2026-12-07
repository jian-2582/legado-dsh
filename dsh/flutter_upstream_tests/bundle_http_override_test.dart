import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

import '../support/bundle_widgets.dart';

void main() {
  bundledWidgets('test/host_upstream/bundle_http_override_test.dart', () {
    // Match operator tests that enable real HTTP while registering their tests.
    TestWidgetsFlutterBinding.ensureInitialized();
    HttpOverrides.global = null;

    test('plain bundled tests retain real loopback HTTP', () async {
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      final subscription = server.listen((request) async {
        request.response.statusCode = HttpStatus.accepted;
        await request.response.close();
      });
      final client = HttpClient();
      try {
        final request = await client.getUrl(Uri.parse('http://127.0.0.1:${server.port}/'));
        final response = await request.close();
        expect(response.statusCode, HttpStatus.accepted);
        await response.drain<void>();
      } finally {
        client.close(force: true);
        await server.close(force: true);
        await subscription.cancel();
      }
    });

    testWidgets('widget tests still refuse real HTTP after the reset', (tester) async {
      await tester.runAsync(() async {
        final client = HttpClient();
        try {
          final request = await client.getUrl(Uri.parse('http://127.0.0.1:1/'));
          final response = await request.close();
          expect(response.statusCode, HttpStatus.badRequest);
          await response.drain<void>();
        } finally {
          client.close(force: true);
        }
      });
    });
  });

  bundledWidgets('test/host_upstream/next_bundle_member.dart', () {
    testWidgets('the next bundle member restores the HTTP override', (tester) async {
      expect(HttpOverrides.current, isNotNull);
      await tester.pump();
    });
  });
}
