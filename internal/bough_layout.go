package moerise

import (
	"cmp"
	"hash/fnv"
	"math"
	"slices"
	"strconv"
	"time"
	"unicode"
)

const boughAlgorithm = "bough-v1"

type boughDocument struct {
	name, sourceHash, excerpt, createTime string
	created, updated                      time.Time
	tags, keywords, relations             []string
	vector                                []float32
	image, pinned                         bool
	wordCount                             int
}

type boughGroup struct {
	id, label, tag string
	notes          []int
}

type boughRandom uint32

func boughSeed(scope, id string) boughRandom {
	hash := fnv.New32a()
	hash.Write([]byte(scope))
	hash.Write([]byte{0})
	hash.Write([]byte(id))
	return boughRandom(hash.Sum32())
}

func (r *boughRandom) next() float64 {
	*r += 0x6D2B79F5
	value := uint32(*r)
	value = (value ^ (value >> 15)) * (value | 1)
	value ^= value + (value^(value>>7))*(value|61)
	return float64(value^(value>>14)) / 4294967296
}

func boughLerp(first, second, fraction float64) float64 {
	return first + (second-first)*fraction
}

func boughOffset(point BoughChainPoint, angle, distance float64) BoughChainPoint {
	point.X += math.Cos(angle) * distance
	point.Y += math.Sin(angle) * distance
	return point
}

func boughChain(start BoughChainPoint, length, angle float64, segments int, bend, jagged float64, rng *boughRandom) []BoughChainPoint {
	knots := make([]BoughChainPoint, segments+1)
	knots[0] = start
	turn := math.Copysign(1, bend)
	for index := 1; index <= segments; index++ {
		step := length / float64(segments) * (.76 + rng.next()*.44)
		if index > 1 {
			angle += turn*(.17+rng.next()*jagged) + bend*.15
			if rng.next() < .65 {
				turn *= -1
			}
		}
		knots[index] = boughOffset(knots[index-1], angle, step)
	}
	const subdivisions = 7
	points := make([]BoughChainPoint, 0, segments*subdivisions+1)
	for index := 0; index < segments; index++ {
		before, start := knots[max(0, index-1)], knots[index]
		end, after := knots[index+1], knots[min(segments, index+2)]
		for sample := 0; sample < subdivisions; sample++ {
			t := float64(sample) / subdivisions
			u := 1 - t
			interpolate := func(before, start, end, after float64) float64 {
				control1 := start + (end-before)*.24
				control2 := end - (after-start)*.24
				return u*u*u*start + 3*u*u*t*control1 + 3*u*t*t*control2 + t*t*t*end
			}
			points = append(points, BoughChainPoint{
				X: interpolate(before.X, start.X, end.X, after.X),
				Y: interpolate(before.Y, start.Y, end.Y, after.Y), Joint: index > 0 && sample == 0,
			})
		}
	}
	last := knots[segments]
	points = append(points, BoughChainPoint{X: last.X, Y: last.Y})
	for index := 1; index < len(points); index++ {
		prev, current := points[index-1], &points[index]
		current.T = prev.T + math.Hypot(current.X-prev.X, current.Y-prev.Y)
	}
	total := points[len(points)-1].T
	for index := range points {
		prev, next := points[max(0, index-1)], points[min(len(points)-1, index+1)]
		points[index].T /= total
		points[index].Angle = math.Atan2(next.Y-prev.Y, next.X-prev.X)
	}
	return points
}

func boughSample(chain []BoughChainPoint, fraction float64) BoughChainPoint {
	index, _ := slices.BinarySearchFunc(chain, fraction, func(point BoughChainPoint, target float64) int {
		return cmp.Compare(point.T, target)
	})
	index = max(1, min(index, len(chain)-1))
	start, end := chain[index-1], chain[index]
	t := (fraction - start.T) / (end.T - start.T)
	return BoughChainPoint{
		X: boughLerp(start.X, end.X, t), Y: boughLerp(start.Y, end.Y, t),
		Angle: start.Angle + math.Remainder(end.Angle-start.Angle, 2*math.Pi)*t,
	}
}

func boughGroups(notes []boughDocument) (string, []boughGroup) {
	frequencies := map[string]int{}
	tagged := 0
	for _, note := range notes {
		if len(note.tags) > 0 {
			tagged++
		}
		for _, tag := range note.tags {
			frequencies[tag]++
		}
	}
	if len(frequencies) < 2 || tagged*10 < len(notes)*3 {
		seasons := []boughGroup{{id: "season:spring", label: "春"}, {id: "season:summer", label: "夏"},
			{id: "season:autumn", label: "秋"}, {id: "season:winter", label: "冬"}}
		for index, note := range notes {
			season := (int(note.created.Month()) + 9) % 12 / 3
			seasons[season].notes = append(seasons[season].notes, index)
		}
		return "seasons", slices.DeleteFunc(seasons, func(group boughGroup) bool { return len(group.notes) == 0 })
	}
	tags := make([]string, 0, len(frequencies))
	for tag := range frequencies {
		tags = append(tags, tag)
	}
	slices.SortFunc(tags, func(first, second string) int {
		if frequencies[first] != frequencies[second] {
			return cmp.Compare(frequencies[second], frequencies[first])
		}
		return cmp.Compare(first, second)
	})
	tags = tags[:min(5, len(tags))]
	slices.Sort(tags)
	indices := make(map[string]int, len(tags))
	groups := make([]boughGroup, 0, len(tags)+1)
	for index, tag := range tags {
		indices[tag] = index
		label := tag
		if runes := []rune(tag); len(runes) > 12 {
			label = string(runes[:12]) + "…"
		}
		groups = append(groups, boughGroup{id: "tag:" + hashBytes([]byte(tag))[:16], label: label, tag: tag})
	}
	var misc []int
	for index, note := range notes {
		best := ""
		for _, tag := range note.tags {
			if _, selected := indices[tag]; selected && (best == "" || frequencies[tag] < frequencies[best] ||
				frequencies[tag] == frequencies[best] && tag < best) {
				best = tag
			}
		}
		if best == "" {
			misc = append(misc, index)
		} else {
			group := &groups[indices[best]]
			group.notes = append(group.notes, index)
		}
	}
	groups = slices.DeleteFunc(groups, func(group boughGroup) bool { return len(group.notes) == 0 })
	if len(misc) > 0 && (len(misc) >= 3 || len(misc)*20 >= len(notes)) {
		groups = append(groups, boughGroup{id: "misc", label: "散记", notes: misc})
	} else {
		for _, note := range misc {
			lightest := 0
			for index := range groups {
				if len(groups[index].notes) < len(groups[lightest].notes) {
					lightest = index
				}
			}
			groups[lightest].notes = append(groups[lightest].notes, note)
		}
	}
	return "tags", groups
}

func newBoughResponse(status string) MapResponse {
	return MapResponse{Status: status, Algorithm: boughAlgorithm, Years: []int{},
		Branches: []BoughBranch{}, Moss: []BoughMoss{}, Labels: []BoughLabel{},
		Points: []MapPoint{}, Links: []MapLink{}}
}

func buildBough(documents []boughDocument, key boughCacheKey, now time.Time) MapResponse {
	response := boughGeometry(documents, key, now)
	encodeBough(&response)
	return response
}

func boughGeometry(documents []boughDocument, key boughCacheKey, now time.Time) MapResponse {
	response := newBoughResponse("empty")
	response.ProjectionRevision = key.revision
	response.GeneratedAt = now.UTC().Format(time.RFC3339Nano)
	slices.SortFunc(documents, func(first, second boughDocument) int {
		if order := first.created.Compare(second.created); order != 0 {
			return order
		}
		return cmp.Compare(first.name, second.name)
	})
	grouping, groups := boughGroups(documents)
	response.Grouping = grouping
	ids := make([]string, len(groups))
	for index, group := range groups {
		ids[index] = group.id
	}
	scope := key.instance + "\x00" + key.user
	response.LayoutFrame = hashBytes(canonicalJSON([]any{scope, boughAlgorithm, grouping, ids, key.epoch}))
	if len(documents) > 0 {
		response.Status = "ready"
		for _, note := range documents {
			year := note.created.Year()
			if len(response.Years) == 0 || response.Years[len(response.Years)-1] != year {
				response.Years = append(response.Years, year)
			}
		}
		motifs, links := boughEchoes(documents, groups)
		response.Links = links
		flowers := boughBlossoms(documents, groups, motifs, now)
		drawBough(&response, documents, groups, flowers, scope+"\x00"+strconv.FormatUint(key.epoch, 10))
	}
	return response
}

type boughCell struct{ x, y int }
type boughMark struct{ x, y, radius float64 }

func boughCellAt(x, y float64) boughCell {
	return boughCell{int(math.Floor(x / 22)), int(math.Floor(y / 22))}
}

func boughPrecision(value float64) float64 {
	return math.Round(value*10000) / 10000
}

func boughLabelWidth(label string) float64 {
	width := 12.0
	for _, character := range label {
		if unicode.Is(unicode.Han, character) {
			width += 7.5
		} else {
			width += 4.5
		}
	}
	return max(24, width)
}

func drawBough(response *MapResponse, notes []boughDocument, groups []boughGroup, flowers []string, scope string) {
	age := 0.0
	switch {
	case len(notes) > 700:
		age = 1
	case len(notes) > 180:
		age = .55
	}
	trunkWidth, trunkLength := boughLerp(17, 28, age), boughLerp(270, 305, age)
	year := response.Years[0]
	trunkRNG := boughSeed(scope, "trunk")
	marks := map[boughCell][]boughMark{}
	addMark := func(x, y, radius float64) {
		cell := boughCellAt(x, y)
		marks[cell] = append(marks[cell], boughMark{x, y, radius})
	}
	addBranch := func(id, group string, year, depth int, start BoughChainPoint, length, angle, bend, jagged,
		width, tip, birth, end float64, fade bool, rng *boughRandom) BoughBranch {
		segments := 4
		if depth >= 2 || fade {
			segments = 2
			if depth == 2 {
				segments = 3
			}
		}
		branch := BoughBranch{ID: id, Depth: depth, GroupID: group, Year: year, W0: width, W1: tip,
			BirthStart: birth, BirthEnd: end, Skeleton: depth <= 1, FadeRoot: fade, Seed: uint32(rng.next() * 4294967296),
			Points: boughChain(start, length, angle, segments, bend, jagged, rng)}
		response.Branches = append(response.Branches, branch)
		for index, point := range branch.Points {
			radius := boughLerp(branch.W0, branch.W1, point.T)*.65 + 3
			addMark(point.X, point.Y, radius)
			if index > 0 {
				previous := branch.Points[index-1]
				addMark((point.X+previous.X)/2, (point.Y+previous.Y)/2, radius)
			}
		}
		if depth <= 1 && width > 6.5 && !fade {
			mossCount := int(math.Round((2 + age*7) * (1.4 - float64(depth)*.7)))
			for index := 0; index < mossCount; index++ {
				point := boughSample(branch.Points, .14+rng.next()*.72)
				offset := boughOffset(point, point.Angle+math.Pi/2, (rng.next()-.5)*width*.78)
				response.Moss = append(response.Moss, BoughMoss{X: offset.X, Y: offset.Y,
					RX: 1.3 + rng.next()*(1.4+age*.9), RY: .95 + rng.next()*(.95+age*.6),
					Rot: point.Angle + (rng.next()-.5)*.8, Year: year, Birth: boughLerp(birth, end, .75)})
			}
		}
		return branch
	}
	for index, root := range [][4]float64{{.84, 2.3, .56, -.25}, {.72, 1.8, .48, -.1},
		{.22, 2.2, .52, .22}, {.34, 1.6, .4, .12}, {.54, 1.1, .42, -.02}} {
		addBranch("root:"+strconv.Itoa(index), "trunk", year, 0, BoughChainPoint{X: root[3] * trunkWidth, Y: -3},
			trunkWidth*root[1], root[0]*math.Pi+(trunkRNG.next()-.5)*.14, -.18, .16,
			trunkWidth*root[2], .5, 0, .07, true, &trunkRNG)
	}
	lower := addBranch("trunk:lower", "trunk", year, 0, BoughChainPoint{Y: -4}, trunkLength*.54,
		-math.Pi/2-.30, -.18, .36, trunkWidth*1.18, trunkWidth*.74, 0, .11, false, &trunkRNG)
	upper := addBranch("trunk:upper", "trunk", year, 0, lower.Points[len(lower.Points)-1], trunkLength*.52,
		-math.Pi/2+.24, .16, .35, trunkWidth*.76, trunkWidth*.38, .08, .18, false, &trunkRNG)
	slots := []struct {
		at                          BoughChainPoint
		angle, length, bend, dx, dy float64
	}{
		{boughSample(upper.Points, .96), -.54, 260, .22, -40, -22},
		{boughSample(upper.Points, .72), -.14, 320, -.24, 47, 27},
		{boughSample(lower.Points, .62), -.83, 310, .26, -45, 36},
		{boughSample(lower.Points, .35), -.07, 334, -.22, 48, 38},
		{boughSample(upper.Points, .43), -.70, 226, .16, -47, -23},
		{boughSample(lower.Points, .23), -.92, 170, -.20, -38, 25},
	}
	response.Points = make([]MapPoint, len(notes))
	labelOrigins := make([]BoughChainPoint, len(groups))
	for index, group := range groups {
		spec := slots[index]
		rng := boughSeed(scope, group.id)
		angle := math.Pi*spec.angle + (rng.next()-.5)*.08
		width := trunkWidth * boughLerp(.46, .53, age)
		birth := .12 + float64(index)*.02
		limb := addBranch(group.id, group.id, year, 1, boughOffset(spec.at, angle, -3), spec.length,
			angle, spec.bend, .29, width, max(2.2, width*.28), birth, birth+.15, false, &rng)
		labelOrigins[index] = boughSample(limb.Points, .68)
		response.Labels = append(response.Labels, BoughLabel{ID: group.id, Label: group.label,
			Count: len(group.notes), Birth: limb.BirthEnd})
		byYear := map[int][]int{}
		slices.Sort(group.notes)
		for _, id := range group.notes {
			yr := notes[id].created.Year()
			byYear[yr] = append(byYear[yr], id)
		}
		var years []int
		for _, yr := range response.Years {
			if len(byYear[yr]) > 0 {
				years = append(years, yr)
			}
		}
		for ordinal, yr := range years {
			list := byYear[yr]
			subCount := int(math.Round(boughLerp(2, 3, age)))
			pool := make([]BoughBranch, 0, subCount*3+4)
			for sub := 0; sub < subCount; sub++ {
				id := group.id + ":" + strconv.Itoa(yr) + ":" + strconv.Itoa(sub)
				rng := boughSeed(scope, id)
				phase := math.Mod(float64(yr)*.61803398875+float64(sub)*.32, 1)
				at := .16 + .8*phase
				origin := boughSample(limb.Points, at)
				length := spec.length * (.30 + rng.next()*.25) * (1.12 - at*.34)
				side, turn := 1-2*float64((sub+yr)%2), .34+rng.next()*.64
				direction := origin.Angle + side*turn
				if boughOffset(origin, direction, length*.85).Y > -32 {
					direction = origin.Angle - side*turn
				}
				direction += math.Remainder(-math.Pi/2-direction, 2*math.Pi) * .12
				width := max(1.9, limb.W0*(.54-at*.18))
				birth := min(.80, limb.BirthStart+.08+.45*float64(ordinal)/float64(max(1, len(years)-1))+rng.next()*.06)
				twig := addBranch(id, group.id, yr, 2, origin, length, direction, (rng.next()-.5)*.32, .22,
					width, max(1.05, width*.32), birth, birth+.12, false, &rng)
				pool = append(pool, twig)
				fineCount := 1 + int(rng.next()+.63)
				for fine := 0; fine < fineCount; fine++ {
					ft := .32 + float64(fine)*.36 + (rng.next()-.5)*.14
					fork := boughSample(twig.Points, ft)
					side := 1 - 2*float64((fine+sub)%2)
					fineBranch := addBranch(id+":"+strconv.Itoa(fine), group.id, yr, 3, fork,
						length*(.34+rng.next()*.32), fork.Angle+side*(.36+rng.next()*.50), side*.08, .10,
						max(1.35, width*.48), .75, birth+.05, birth+.15, false, &rng)
					pool = append(pool, fineBranch)
				}
			}
			baseCount := len(pool)
			baseCapacity := baseCount * 8
			for added := 0; added < min(4, max(0, (len(list)-baseCapacity+7)/8)); added++ {
				parent := pool[added%baseCount]
				id := parent.ID + ":spur:" + strconv.Itoa(added)
				rng := boughSeed(scope, id)
				fork := boughSample(parent.Points, .50+rng.next()*.32)
				side := 1 - 2*float64(added%2)
				spur := addBranch(id, group.id, yr, 3, fork, 35+rng.next()*22, fork.Angle+side*(.45+rng.next()*.40),
					side*.09, .12, 1.45, .65, min(.90, parent.BirthEnd), min(.99, parent.BirthEnd+.09), false, &rng)
				pool = append(pool, spur)
			}
			for rank, id := range list {
				note := notes[id]
				rng := boughSeed(scope, note.name)
				twig, slot := pool[rank%baseCount], rank/baseCount
				if rank >= baseCapacity && len(pool) > baseCount {
					extra := rank - baseCapacity
					if extra/8 < len(pool)-baseCount {
						twig, slot = pool[baseCount+extra/8], extra%8
					}
				}
				at := .16 + (float64(slot%8)+.5)/8*.78 + (rng.next()-.5)*.045
				anchor := boughSample(twig.Points, at)
				angle := anchor.Angle + (1-2*float64((rank+slot)%2))*(math.Pi*.44+(rng.next()-.5)*.28)
				kind, reason, lod := "bud", flowers[id], 0
				size := 7.4 + rng.next()*3.2
				if reason == "red_bud" {
					kind, reason, size = "red_bud", "", size+1.2
				} else if reason != "" {
					kind, size = "blossom", 15.5+rng.next()*4.5
				}
				if kind != "blossom" {
					stride := max(1, (len(list)+15)/16)
					if len(notes) > 100 && rank%stride != 0 {
						lod = 1 + rank%2
					}
				}
				position := boughOffset(anchor, angle, boughLerp(twig.W0, twig.W1, at)*.44+1.5)
				size *= .88 + min(float64(note.wordCount)/280, 1)*.34
				response.Points[id] = MapPoint{Name: note.name, SourceHash: note.sourceHash, X: position.X, Y: position.Y,
					OutAngle: angle, Rotation: rng.next() * 2 * math.Pi, Size: size, Kind: kind, Reason: reason,
					GroupID: group.id, Year: yr, Month: int(note.created.Month()), LOD: lod, Sprite: int(rng.next() * 12),
					Birth:     min(.98, max(twig.BirthEnd, .18+.8*float64(id)/float64(len(notes)))),
					WordCount: note.wordCount, Tags: note.tags, Excerpt: note.excerpt, CreateTime: note.createTime}
			}
		}
	}
	for _, point := range response.Points {
		radius := point.Size
		if point.Kind != "blossom" {
			radius *= .60
		}
		addMark(point.X, point.Y, radius+3)
	}
	for index := range response.Labels {
		label := &response.Labels[index]
		spec, anchor := slots[index], labelOrigins[index]
		halfWidth := boughLabelWidth(label.Label)
		best := math.Inf(1)
		for step := 0; step < 40; step++ {
			angles := [8]float64{0, 1, -1, 2, -2, 3, -3, 4}
			angle := math.Atan2(spec.dy, spec.dx) + angles[step%8]*math.Pi/4
			position := boughOffset(anchor, angle, 43+float64(step/8)*22)
			score := float64(step) * .13
			first := boughCellAt(position.X-halfWidth-27, position.Y-40)
			last := boughCellAt(position.X+halfWidth+27, position.Y+40)
			for xx := first.x; xx <= last.x; xx++ {
				for yy := first.y; yy <= last.y; yy++ {
					for _, mark := range marks[boughCell{xx, yy}] {
						dx := max(0, math.Abs(mark.x-position.X)-halfWidth)
						dy := max(0, math.Abs(mark.y-position.Y)-11)
						if dx*dx+dy*dy < mark.radius*mark.radius {
							score += 4 + mark.radius*.3
						}
					}
				}
			}
			for _, prior := range response.Labels[:index] {
				if math.Abs(prior.X-position.X) < halfWidth+boughLabelWidth(prior.Label) && math.Abs(prior.Y-position.Y) < 24 {
					score += 30
				}
			}
			if score < best {
				best, label.X, label.Y = score, position.X, position.Y
			}
		}
	}
	response.Bounds = boughBounds(response)
	for index := range response.Branches {
		branch := &response.Branches[index]
		branch.W0, branch.W1 = boughPrecision(branch.W0), boughPrecision(branch.W1)
		branch.BirthStart, branch.BirthEnd = boughPrecision(branch.BirthStart), boughPrecision(branch.BirthEnd)
		for sample := range branch.Points {
			point := &branch.Points[sample]
			point.X, point.Y, point.Angle, point.T = boughPrecision(point.X), boughPrecision(point.Y),
				boughPrecision(point.Angle), boughPrecision(point.T)
		}
	}
	for index := range response.Points {
		point := &response.Points[index]
		point.X, point.Y, point.Rotation, point.OutAngle = boughPrecision(point.X), boughPrecision(point.Y),
			boughPrecision(point.Rotation), boughPrecision(point.OutAngle)
		point.Size, point.Birth = boughPrecision(point.Size), boughPrecision(point.Birth)
	}
}

func boughBounds(response *MapResponse) *BoughBounds {
	bounds := BoughBounds{math.Inf(1), math.Inf(-1), math.Inf(1), math.Inf(-1)}
	extend := func(x, y, rx, ry float64) {
		bounds.MinX, bounds.MaxX = min(bounds.MinX, x-rx), max(bounds.MaxX, x+rx)
		bounds.MinY, bounds.MaxY = min(bounds.MinY, y-ry), max(bounds.MaxY, y+ry)
	}
	for _, branch := range response.Branches {
		for _, point := range branch.Points {
			margin := boughLerp(branch.W0, branch.W1, point.T)
			extend(point.X, point.Y, margin, margin)
		}
	}
	for _, point := range response.Points {
		extend(point.X, point.Y, point.Size, point.Size)
	}
	for _, label := range response.Labels {
		extend(label.X, label.Y, boughLabelWidth(label.Label), 14)
	}
	return &bounds
}
