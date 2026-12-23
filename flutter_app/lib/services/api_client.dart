import 'dart:convert';
import 'package:http/http.dart' as http;

class ApiException implements Exception {
  final int statusCode;
  final String message;
  const ApiException(this.statusCode, this.message);

  @override
  String toString() => 'HTTP $statusCode: $message';
}

class ApiClient {
  String baseUrl;
  String token;

  ApiClient({required this.baseUrl, required this.token});

  String get normalizedBase => baseUrl.trim().replaceAll(RegExp(r'/+$'), '');

  Map<String, String> get _headers => {
        'Content-Type': 'application/json',
        if (token.isNotEmpty) 'Authorization': 'Bearer $token',
      };

  Uri wsControlUri() {
    final uri = Uri.parse(normalizedBase);
    final wsScheme = uri.scheme == 'https' ? 'wss' : 'ws';
    return uri.replace(
      scheme: wsScheme,
      path: '/ws/control',
      queryParameters: {'token': token},
    );
  }

  Future<Map<String, dynamic>> getJson(String path) async {
    final res = await http
        .get(Uri.parse('$normalizedBase$path'), headers: _headers)
        .timeout(const Duration(seconds: 15));
    return _decode(res);
  }

  Future<Map<String, dynamic>> postJson(String path, Map<String, dynamic> body) async {
    final res = await http
        .post(
          Uri.parse('$normalizedBase$path'),
          headers: _headers,
          body: jsonEncode(body),
        )
        .timeout(const Duration(seconds: 35));
    return _decode(res);
  }

  Future<Map<String, dynamic>> deleteJson(String path) async {
    final res = await http
        .delete(Uri.parse('$normalizedBase$path'), headers: _headers)
        .timeout(const Duration(seconds: 15));
    return _decode(res);
  }

  Future<List<int>> getBytes(String path) async {
    final res = await http
        .get(Uri.parse('$normalizedBase$path'), headers: _headers)
        .timeout(const Duration(seconds: 15));
    if (res.statusCode >= 400) {
      throw ApiException(res.statusCode, 'Failed to fetch binary payload');
    }
    return res.bodyBytes;
  }

  Map<String, dynamic> _decode(http.Response res) {
    Map<String, dynamic> data = {};
    if (res.body.isNotEmpty) {
      final parsed = jsonDecode(res.body);
      if (parsed is Map<String, dynamic>) {
        data = parsed;
      }
    }
    if (res.statusCode >= 400) {
      final msg = data['message'] ?? data['error'] ?? res.reasonPhrase ?? 'Request failed';
      throw ApiException(res.statusCode, msg.toString());
    }
    return data;
  }
}
