"""The messages of the SafeSky Network API (API specification 4.2, 4.4 and 4.6)."""

from __future__ import annotations

import time
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Dict, Iterable, List, Optional, Tuple

if TYPE_CHECKING:
    from .link import LinkStatus

#: Aircraft types a client may send (specification 4.4): every type but MILITARY, STATIC_OBJECT and SLACKLINE.
#: A drone sends its position with UAV like any other aircraft.
SENDABLE_TYPES = (
    "UNKNOWN", "GLIDER", "PARA_GLIDER", "HAND_GLIDER", "HELICOPTER", "UAV", "PARACHUTE", "MOTORPLANE", "JET",
    "AIRSHIP", "BALLOON", "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR", "THREE_AXES_LIGHT_PLANE", "PAV",
)

#: The frozen type codes of the UDP layouts (specification 5.2). A code never changes meaning.
TYPE_CODES = (
    "UNKNOWN", "GLIDER", "PARA_GLIDER", "HAND_GLIDER", "HELICOPTER", "UAV", "PARACHUTE", "MOTORPLANE", "JET",
    "AIRSHIP", "BALLOON", "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR", "THREE_AXES_LIGHT_PLANE", "PAV", "MILITARY",
    "STATIC_OBJECT", "SLACKLINE",
)

AIRBORNE = "AIRBORNE"
GROUNDED = "GROUNDED"

#: The transponder type of an advisory item (specification 4.9).
ADVISORY = "ADVISORY"


@dataclass
class Position:
    """One position of one aircraft.

    Units: degrees for ``latitude``, ``longitude`` and ``course`` (true), metres above mean sea level for
    ``altitude``, metres per second for ``ground_speed`` and ``vertical_rate``, metres for the accuracies.
    ``last_update`` is the time of the fix in seconds since the epoch (UTC); left empty, it is set when the
    position is sent. ``id`` is your own stable identifier for the aircraft, at most 20 characters, never personal
    data. ``rf_ids`` lists at most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID).
    """

    id: str
    latitude: float
    longitude: float
    altitude: float
    ground_speed: float
    course: float
    aircraft_type: str
    status: str = AIRBORNE
    last_update: Optional[int] = None
    vertical_rate: Optional[float] = None
    call_sign: Optional[str] = None
    rf_ids: Optional[List[str]] = None
    accuracy: Optional[float] = None
    altitude_accuracy: Optional[float] = None

    def stamped(self) -> "Position":
        """This position with ``last_update`` set to now when it was left empty."""
        if self.last_update is not None:
            return self
        copy = Position(**self.__dict__)
        copy.last_update = int(time.time())
        return copy

    def validate(self) -> None:
        """Checks what the library can check before sending. The API checks everything again."""
        if not self.id or len(self.id) > 20 or not self.id.isascii() or not self.id.isprintable() or " " in self.id:
            raise ValueError("id: 1 to 20 printable ASCII characters without spaces")
        if not -90 <= self.latitude <= 90 or not -180 <= self.longitude <= 180:
            raise ValueError("latitude or longitude out of range")
        if self.aircraft_type not in SENDABLE_TYPES:
            raise ValueError(f"aircraft_type: one of {', '.join(SENDABLE_TYPES)}")
        if self.status not in (AIRBORNE, GROUNDED):
            raise ValueError("status: AIRBORNE or GROUNDED")
        if self.rf_ids is not None and len(self.rf_ids) > 3:
            raise ValueError("rf_ids: at most 3")
        if self.call_sign is not None and not self.call_sign.isascii():
            raise ValueError("call_sign: ASCII characters only")

    def to_json(self) -> Dict[str, Any]:
        out: Dict[str, Any] = {
            "id": self.id, "latitude": self.latitude, "longitude": self.longitude, "altitude": self.altitude,
            "last_update": self.last_update, "ground_speed": self.ground_speed, "course": self.course,
            "aircraft_type": self.aircraft_type, "status": self.status,
        }
        for name in ("vertical_rate", "call_sign", "rf_ids", "accuracy", "altitude_accuracy"):
            value = getattr(self, name)
            if value is not None:
                out[name] = value
        return out


@dataclass
class Advisory:
    """The area of an advisory (specification 4.9). Over HTTPS it carries the radius, the remarks and the
    outline; over UDP, the radius only, when the reply carries it.

    ``radius`` is in metres from the centre of the item: a circle of this radius always holds the whole area, so
    it is the safe side when you draw a circle only. ``remarks`` is free text from the operator, when given.
    ``area`` is the outline as a GeoJSON geometry object (a ``Polygon`` or a ``MultiPolygon``, left as the API
    sent it), when the operator declared one; None for an area around a point.
    """

    radius: Optional[int] = None
    remarks: Optional[str] = None
    area: Optional[Dict[str, Any]] = None

    @staticmethod
    def from_json(d: Dict[str, Any]) -> "Advisory":
        area = d.get("area")
        return Advisory(radius=d.get("radius"), remarks=d.get("remarks"),
                        area=area if isinstance(area, dict) else None)


@dataclass
class TrafficItem:
    """One aircraft around you, or one advisory. ``id`` is the identifier the Network shows, never the sender's
    own ``id``. ``distance`` is in metres from the point you asked about (absent for an area query).

    An advisory announces an activity in an area (most often a drone operation) rather than an aircraft in
    flight: its ``transponder_type`` is ``ADVISORY``, its position is the centre of the area, and over HTTPS it
    carries its ``advisory`` (the radius, the remarks and the outline); over UDP its ``advisory`` holds the radius
    only, when the reply carries it. Aircraft have no ``advisory``. The client lists advisories apart from the
    aircraft, in ``advisories``.
    """

    id: str
    latitude: float
    longitude: float
    altitude: Optional[int]
    last_update: int
    ground_speed: Optional[float]
    course: Optional[float]
    aircraft_type: str
    status: str
    vertical_rate: Optional[float] = None
    call_sign: Optional[str] = None
    transponder_type: Optional[str] = None
    distance: Optional[int] = None
    advisory: Optional[Advisory] = None

    @property
    def is_advisory(self) -> bool:
        """True for an advisory, told by its transponder type whatever the case."""
        return (self.transponder_type or "").upper() == ADVISORY

    @staticmethod
    def from_json(d: Dict[str, Any]) -> "TrafficItem":
        advisory = d.get("advisory")
        return TrafficItem(
            id=d["id"], latitude=d["latitude"], longitude=d["longitude"], altitude=d.get("altitude"),
            last_update=d.get("last_update"), ground_speed=d.get("ground_speed"), course=d.get("course"),
            aircraft_type=d.get("aircraft_type", "UNKNOWN"), status=d.get("status", AIRBORNE),
            vertical_rate=d.get("vertical_rate"), call_sign=d.get("call_sign"),
            transponder_type=d.get("transponder_type"), distance=d.get("distance"),
            advisory=Advisory.from_json(advisory) if isinstance(advisory, dict) else None)


def split_advisories(items: Iterable[TrafficItem]) -> Tuple[List[TrafficItem], List[TrafficItem]]:
    """The aircraft and the advisories of one answer, apart, each list in the order received. An older server
    and the UDP layouts put the advisories among the aircraft, told apart by their transponder type."""
    traffic: List[TrafficItem] = []
    advisories: List[TrafficItem] = []
    for item in items:
        (advisories if item.is_advisory else traffic).append(item)
    return traffic, advisories


@dataclass
class Refusal:
    """Why the API refused a message: ``reason`` is a stable key (specification 4.6), ``field`` names the
    offending field when there is one, ``message`` explains it in plain words."""

    status: int
    reason: str
    field: Optional[str]
    message: str


@dataclass
class SendResult:
    """The outcome of :meth:`Client.send_position`.

    ``accepted`` is True when the API took the position, None when no answer came back over UDP (the datagram
    or its reply was lost, or the API dropped a position sent too fast). ``skipped`` is True when the library
    did not send at all because the same aircraft was sent less than a second ago, or a newer position of the
    same aircraft replaced this one while it waited; ``traffic`` and ``advisories`` then repeat the last ones
    received for it. ``traffic`` holds the aircraft around the position and ``advisories`` the advisories
    (activities announced in an area, most often drone operations), over both transports. ``link`` is the UDP
    link as the client sees it after this send (None over HTTPS)."""

    accepted: Optional[bool]
    traffic: List[TrafficItem] = field(default_factory=list)
    advisories: List[TrafficItem] = field(default_factory=list)
    transport: str = "udp"
    skipped: bool = False
    link: Optional["LinkStatus"] = None


@dataclass
class BatchResult:
    """The outcome of :meth:`Client.send_positions`: how many positions were kept, and the refused ones with
    their index in the list you sent."""

    accepted_count: int
    refused: List[Dict[str, Any]] = field(default_factory=list)


@dataclass
class TrafficResult:
    """The outcome of :meth:`Client.get_traffic`: the aircraft in ``traffic``, the advisories in ``advisories``,
    and the limits the API applied."""

    traffic: List[TrafficItem]
    advisories: List[TrafficItem] = field(default_factory=list)
    limits: Dict[str, Any] = field(default_factory=dict)
