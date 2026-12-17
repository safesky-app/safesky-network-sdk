namespace SafeSky.Network;

/// <summary>Base class of every error of this library.</summary>
public class SafeSkyNetworkException : Exception
{
    /// <summary>An error with its message.</summary>
    public SafeSkyNetworkException(string message, Exception? inner = null) : base(message, inner) { }
}

/// <summary>The API refused the request. <see cref="Reason"/> is a stable key you can test in code.</summary>
public class RefusedException : SafeSkyNetworkException
{
    /// <summary>A refusal of the API.</summary>
    public RefusedException(Refusal refusal)
        : base($"{refusal.Status} {refusal.Reason}: {refusal.Message}") => Refusal = refusal;

    /// <summary>The refusal: status, reason, field and message.</summary>
    public Refusal Refusal { get; }

    /// <summary>A stable key, for example <c>units</c>, <c>missing_field</c>, <c>signature</c>.</summary>
    public string Reason => Refusal.Reason;

    /// <summary>The HTTP status (400 for a refusal of the UDP text layout, which carries none).</summary>
    public int Status => Refusal.Status;

    /// <summary>The offending field, when there is one.</summary>
    public string? Field => Refusal.Field;
}

/// <summary>The API still answered 429 after the library waited as asked.</summary>
public class RateLimitedException : RefusedException
{
    /// <summary>A 429 that persisted.</summary>
    public RateLimitedException(Refusal refusal, TimeSpan? retryAfter) : base(refusal) => RetryAfter = retryAfter;

    /// <summary>What the last <c>Retry-After</c> asked for, when it was given.</summary>
    public TimeSpan? RetryAfter { get; }
}

/// <summary>The API could not be reached, after the retries.</summary>
public class TransportException : SafeSkyNetworkException
{
    /// <summary>A transport error.</summary>
    public TransportException(string message, Exception? inner = null) : base(message, inner) { }
}
