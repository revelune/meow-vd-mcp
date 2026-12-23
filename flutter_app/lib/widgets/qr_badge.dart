import 'package:flutter/material.dart';

class QrBadge extends StatelessWidget {
  final String data;
  final double size;

  const QrBadge({super.key, required this.data, this.size = 112});

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      padding: const EdgeInsets.all(8),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(10),
      ),
      child: CustomPaint(
        painter: _MatrixPainter(data),
      ),
    );
  }
}

class _MatrixPainter extends CustomPainter {
  final String data;
  _MatrixPainter(this.data);

  @override
  void paint(Canvas canvas, Size size) {
    const grid = 21;
    final cell = size.width / grid;
    final paint = Paint()..color = const Color(0xFF0F172A);

    int h = 2166136261;
    for (final code in data.codeUnits) {
      h ^= code;
      h = (h * 16777619) & 0xFFFFFFFF;
    }

    bool isFinder(int r, int c) =>
        (r < 7 && c < 7) || (r < 7 && c >= grid - 7) || (r >= grid - 7 && c < 7);

    bool finderOn(int r, int c) {
      final rr = r >= grid - 7 ? r - (grid - 7) : r;
      final cc = c >= grid - 7 ? c - (grid - 7) : c;
      if (rr == 0 || rr == 6 || cc == 0 || cc == 6) return true;
      return rr >= 2 && rr <= 4 && cc >= 2 && cc <= 4;
    }

    int s = h;
    for (int r = 0; r < grid; r++) {
      for (int c = 0; c < grid; c++) {
        bool on;
        if (isFinder(r, c)) {
          on = finderOn(r, c);
        } else {
          s = (s * 1664525 + 1013904223) & 0xFFFFFFFF;
          on = (s & 1) == 1;
        }
        if (on) {
          canvas.drawRect(Rect.fromLTWH(c * cell, r * cell, cell, cell), paint);
        }
      }
    }
  }

  @override
  bool shouldRepaint(covariant _MatrixPainter oldDelegate) => oldDelegate.data != data;
}
