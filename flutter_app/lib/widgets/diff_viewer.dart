import 'package:flutter/material.dart';

class DiffViewer extends StatelessWidget {
  final String diff;

  const DiffViewer({super.key, required this.diff});

  @override
  Widget build(BuildContext context) {
    final lines = diff.split('\n');
    return Container(
      width: double.infinity,
      constraints: const BoxConstraints(maxHeight: 200),
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: const Color(0xFF090C12),
        borderRadius: BorderRadius.circular(8),
        border: Border.all(color: const Color(0xFF252F42)),
      ),
      child: SingleChildScrollView(
        child: SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: lines.map((line) {
              Color color = const Color(0xFFD1D5DB);
              if (line.startsWith('+') && !line.startsWith('+++')) {
                color = const Color(0xFF4ADE80);
              } else if (line.startsWith('-') && !line.startsWith('---')) {
                color = const Color(0xFFF87171);
              } else if (line.startsWith('@@')) {
                color = const Color(0xFF60A5FA);
              }
              return Text(
                line,
                style: TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 11.5,
                  color: color,
                  height: 1.4,
                ),
              );
            }).toList(),
          ),
        ),
      ),
    );
  }
}
