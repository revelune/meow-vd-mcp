import 'package:flutter/material.dart';

import 'screens/connect_sheet.dart';
import 'screens/home_shell.dart';
import 'services/app_controller.dart';
import 'theme/app_theme.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const MeowVdStudioApp());
}

class MeowVdStudioApp extends StatefulWidget {
  const MeowVdStudioApp({super.key});

  @override
  State<MeowVdStudioApp> createState() => _MeowVdStudioAppState();
}

class _MeowVdStudioAppState extends State<MeowVdStudioApp> {
  final AppController _controller = AppController();

  @override
  void initState() {
    super.initState();
    _controller.addListener(_onState);
    _controller.init();
  }

  void _onState() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _controller.removeListener(_onState);
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Meow VD Studio',
      debugShowCheckedModeBanner: false,
      theme: AppTheme.light(),
      darkTheme: AppTheme.dark(),
      themeMode: _controller.darkMode ? ThemeMode.dark : ThemeMode.light,
      home: _controller.connected
          ? HomeShell(controller: _controller)
          : ConnectView(controller: _controller),
    );
  }
}
