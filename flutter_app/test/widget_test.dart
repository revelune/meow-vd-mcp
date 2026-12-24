import 'package:flutter_test/flutter_test.dart';
import 'package:meow_vd_studio/main.dart';

void main() {
  testWidgets('MeowVdStudioApp renders Standalone ConnectView initially', (WidgetTester tester) async {
    await tester.pumpWidget(const MeowVdStudioApp());
    await tester.pump();
    expect(find.text('Meow VD Studio 2.0'), findsOneWidget);
    expect(find.text('一键启动本机独立模式 (免容器)'), findsOneWidget);
  });
}
