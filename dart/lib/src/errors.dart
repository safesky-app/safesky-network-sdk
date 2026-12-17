/// The exceptions thrown by the client.
library;

import 'models.dart';

/// Base class of every exception of this library.
class SafeSkyNetworkException implements Exception {
  final String message;

  const SafeSkyNetworkException(this.message);

  @override
  String toString() => '$runtimeType: $message';
}

/// The API refused the request. [reason] is a stable key you can test in code, [field] names the offending
/// field when there is one and [message] explains it in plain words.
class RefusedException extends SafeSkyNetworkException {
  final Refusal refusal;

  RefusedException(this.refusal) : super(refusal.message);

  int get status => refusal.status;

  String get reason => refusal.reason;

  String? get field => refusal.field;

  @override
  String toString() => '$runtimeType: $refusal';
}

/// The API still answered 429 after the library waited as asked. [retryAfter] is what the API asked for last.
class RateLimitedException extends RefusedException {
  final Duration? retryAfter;

  RateLimitedException(super.refusal, this.retryAfter);
}

/// The API could not be reached, after the retries.
class TransportException extends SafeSkyNetworkException {
  const TransportException(super.message);
}
