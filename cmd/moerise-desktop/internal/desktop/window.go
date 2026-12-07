package desktop

import "encoding/json"

const (
	DefaultWidth  = 1240
	DefaultHeight = 820
	MinWidth      = 560
	MinHeight     = 420
	geometryLimit = 1 << 20
)

type WindowGeometry struct {
	Width     int  `json:"width"`
	Height    int  `json:"height"`
	X         *int `json:"x,omitempty"`
	Y         *int `json:"y,omitempty"`
	Maximized bool `json:"maximized"`
}

type WindowBounds struct {
	X, Y, Width, Height int
}

type WindowPlacement struct {
	Bounds    WindowBounds
	Maximized bool
}

func (placement WindowPlacement) Geometry() *WindowGeometry {
	bounds := placement.Bounds
	return &WindowGeometry{Width: bounds.Width, Height: bounds.Height, X: &bounds.X, Y: &bounds.Y, Maximized: placement.Maximized}
}

func (geometry *WindowGeometry) UnmarshalJSON(data []byte) error {
	type fields WindowGeometry
	var decoded fields
	if err := json.Unmarshal(data, &decoded); err != nil {
		*geometry = WindowGeometry{}
		return nil
	}
	*geometry = WindowGeometry(decoded)
	return nil
}

func (geometry *WindowGeometry) validSize() bool {
	return geometry.Width > 0 && geometry.Width <= geometryLimit && geometry.Height > 0 && geometry.Height <= geometryLimit
}

func (geometry *WindowGeometry) hasPosition() bool {
	return geometry.X != nil && geometry.Y != nil &&
		*geometry.X >= -geometryLimit && *geometry.X <= geometryLimit &&
		*geometry.Y >= -geometryLimit && *geometry.Y <= geometryLimit
}

func RestoreWindow(geometry *WindowGeometry, primary WindowBounds, otherWorkAreas []WindowBounds) WindowPlacement {
	bounds := WindowBounds{Width: DefaultWidth, Height: DefaultHeight}
	placed := false
	var maximized bool
	work := primary
	if geometry != nil && geometry.validSize() {
		bounds.Width, bounds.Height, maximized = geometry.Width, geometry.Height, geometry.Maximized
		if geometry.hasPosition() {
			bounds.X, bounds.Y = *geometry.X, *geometry.Y
			overlap := bounds.overlap(primary)
			for _, area := range otherWorkAreas {
				if covered := bounds.overlap(area); covered > overlap {
					overlap, work = covered, area
				}
			}
			placed = overlap > 0
		}
	}
	if work.Width > 0 && work.Height > 0 {
		bounds.Width = min(max(bounds.Width, MinWidth), work.Width)
		bounds.Height = min(max(bounds.Height, MinHeight), work.Height)
		if placed {
			bounds.X = max(work.X, min(bounds.X, work.X+work.Width-bounds.Width))
			bounds.Y = max(work.Y, min(bounds.Y, work.Y+work.Height-bounds.Height))
		} else {
			bounds.X = work.X + (work.Width-bounds.Width)/2
			bounds.Y = work.Y + (work.Height-bounds.Height)/2
		}
	}
	return WindowPlacement{Bounds: bounds, Maximized: maximized}
}

func (bounds WindowBounds) overlap(area WindowBounds) int64 {
	width := min(bounds.X+bounds.Width, area.X+area.Width) - max(bounds.X, area.X)
	height := min(bounds.Y+bounds.Height, area.Y+area.Height) - max(bounds.Y, area.Y)
	return int64(max(0, width)) * int64(max(0, height))
}
