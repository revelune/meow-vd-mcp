import 'package:flutter_test/flutter_test.dart';
import 'package:meow_vd_studio/main.dart';

void main() {
  testWidgets('MeowVdStudioApp renders ConnectView initially', (WidgetTester tester) async {
    await tester.pumpWidget(const MeowVdStudioApp());
    await tester.pump();
    expect(find.text('Meow VD Studio'), findsOneWidget);
    expect(find.text('连接并进入 Studio'), findsOneWidget);
  });
}
