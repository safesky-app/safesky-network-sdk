"""SafeSky Network API client for Python.

    from safesky_network import Client, Position

    with Client("ssn_test_...") as client:
        result = client.send_position(Position(id="my-aircraft-1", latitude=50.69, longitude=4.39, altitude=450,
                                               ground_speed=42, course=270, aircraft_type="MOTORPLANE"))
        for aircraft in result.traffic:
            print(aircraft.id, aircraft.distance)
"""

from . import units
from .client import PRODUCTION, SANDBOX, Client
from .errors import RateLimitedError, RefusedError, SafeSkyNetworkError, TransportError
from .link import LinkObserver, LinkState, LinkStatus, LinkSupervisionOptions
from .models import (ADVISORY, AIRBORNE, GROUNDED, SENDABLE_TYPES, TYPE_CODES, Advisory, BatchResult, Position,
                     Refusal, SendResult, TrafficItem, TrafficResult)

__version__ = "0.3.2"

__all__ = [
    "Client", "SANDBOX", "PRODUCTION", "Position", "TrafficItem", "Advisory", "SendResult", "BatchResult",
    "TrafficResult", "Refusal", "SafeSkyNetworkError", "RefusedError", "RateLimitedError", "TransportError",
    "AIRBORNE", "GROUNDED", "ADVISORY",
    "SENDABLE_TYPES", "TYPE_CODES", "LinkState", "LinkStatus", "LinkSupervisionOptions", "LinkObserver",
    "units", "__version__",
]
