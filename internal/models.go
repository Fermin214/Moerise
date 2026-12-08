package moerise

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
)

type ServiceError struct {
	Code      string
	Message   string
	Status    int
	Retryable bool
}

func (e *ServiceError) Error() string { return e.Message }

func failure(code, message string, status int, retryable bool) error {
	return &ServiceError{code, message, status, retryable}
}

func upstreamError(code, message string) error {
	return failure(code, message, http.StatusServiceUnavailable, true)
}

func errorCode(err error) string {
	var service *ServiceError
	if errors.As(err, &service) {
		return service.Code
	}
	return "SYNC_INTERNAL"
}

func newID() string {
	var data [16]byte
	if _, err := rand.Read(data[:]); err != nil {
		panic("cannot obtain operating system randomness")
	}
	data[6] = (data[6] & 0x0f) | 0x40
	data[8] = (data[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", data[:4], data[4:6], data[6:8], data[8:10], data[10:])
}

func derivedID(secret string, parts ...string) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(strings.Join(parts, "\x00")))
	data := mac.Sum(nil)[:16]
	data[6], data[8] = data[6]&0x0f|0x80, data[8]&0x3f|0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", data[:4], data[4:6], data[6:8], data[8:10], data[10:])
}

func hashBytes(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func nowText() string     { return time.Now().UTC().Format("2006-01-02T15:04:05.000000Z") }
func nowSeconds() float64 { return float64(time.Now().UnixNano()) / 1e9 }

type Memo struct {
	Name        string           `json:"name"`
	Creator     string           `json:"creator"`
	Content     string           `json:"content"`
	State       string           `json:"state"`
	Visibility  string           `json:"visibility"`
	CreateTime  string           `json:"create_time"`
	UpdateTime  string           `json:"update_time"`
	Tags        []string         `json:"tags"`
	Attachments []map[string]any `json:"attachments"`
	Relations   []map[string]any `json:"relations"`
	Pinned      bool             `json:"pinned"`
	SourceHash  string           `json:"source_hash"`
	ContentHash string           `json:"content_hash"`
	Revision    int64            `json:"revision,omitempty"`
}

type AttachmentReceipt struct {
	Name          string `json:"name"`
	Position      int    `json:"position"`
	ContentSHA256 string `json:"content_sha256"`
	ReceiptDigest string `json:"receipt_digest"`
}

type Note struct {
	InstanceID         string              `json:"instance_id"`
	Name               string              `json:"name"`
	Creator            string              `json:"creator"`
	State              string              `json:"state"`
	Pinned             bool                `json:"pinned"`
	Visibility         string              `json:"visibility"`
	Content            string              `json:"content"`
	Tags               []string            `json:"tags"`
	Attachments        []map[string]any    `json:"attachments"`
	AttachmentReceipts []AttachmentReceipt `json:"attachment_receipts,omitempty"`
	CreateTime         string              `json:"create_time"`
	UpdateTime         string              `json:"update_time"`
	SourceHash         string              `json:"source_hash"`
	Revision           int64               `json:"revision,omitempty" jsonschema:"Monotonic note revision within a sync generation"`
	URL                string              `json:"url"`
}

type SyncNotesResponse struct {
	Mode           string   `json:"mode"`
	Items          []Note   `json:"items"`
	Deleted        []string `json:"deleted"`
	NextCursor     string   `json:"next_cursor"`
	HasMore        bool     `json:"has_more"`
	SyncGeneration string   `json:"sync_generation"`
}

type BoughBounds struct {
	MinX float64 `json:"min_x"`
	MaxX float64 `json:"max_x"`
	MinY float64 `json:"min_y"`
	MaxY float64 `json:"max_y"`
}

type BoughChainPoint struct {
	X     float64 `json:"x"`
	Y     float64 `json:"y"`
	Angle float64 `json:"angle"`
	T     float64 `json:"t"`
	Joint bool    `json:"joint,omitempty"`
}

type BoughBranch struct {
	ID         string            `json:"id"`
	Depth      int               `json:"depth"`
	GroupID    string            `json:"group_id"`
	Year       int               `json:"year"`
	W0         float64           `json:"w0"`
	W1         float64           `json:"w1"`
	BirthStart float64           `json:"birth_start"`
	BirthEnd   float64           `json:"birth_end"`
	Skeleton   bool              `json:"skeleton,omitempty"`
	FadeRoot   bool              `json:"fade_root,omitempty"`
	Seed       uint32            `json:"seed"`
	Points     []BoughChainPoint `json:"points"`
}

type BoughMoss struct {
	X     float64 `json:"x"`
	Y     float64 `json:"y"`
	RX    float64 `json:"rx"`
	RY    float64 `json:"ry"`
	Rot   float64 `json:"rot"`
	Year  int     `json:"year"`
	Birth float64 `json:"birth"`
}

type BoughLabel struct {
	ID    string  `json:"id"`
	Label string  `json:"label"`
	Count int     `json:"count"`
	X     float64 `json:"x"`
	Y     float64 `json:"y"`
	Birth float64 `json:"birth"`
}

type MapPoint struct {
	Name       string   `json:"name"`
	SourceHash string   `json:"source_hash"`
	X          float64  `json:"x"`
	Y          float64  `json:"y"`
	OutAngle   float64  `json:"out_angle"`
	Rotation   float64  `json:"rotation"`
	Size       float64  `json:"size"`
	Kind       string   `json:"kind"`
	Reason     string   `json:"reason,omitempty"`
	GroupID    string   `json:"group_id"`
	Year       int      `json:"year"`
	Month      int      `json:"month"`
	LOD        int      `json:"lod"`
	Sprite     int      `json:"sprite"`
	Birth      float64  `json:"birth"`
	WordCount  int      `json:"word_count"`
	Tags       []string `json:"tags"`
	Excerpt    string   `json:"excerpt,omitempty"`
	CreateTime string   `json:"create_time,omitempty"`
}

type MapLink struct {
	Source string  `json:"source"`
	Target string  `json:"target"`
	Weight float64 `json:"weight"`
}

type MapResponse struct {
	Status             string        `json:"status"`
	LayoutVersion      string        `json:"layout_version"`
	LayoutFrame        string        `json:"layout_frame"`
	Algorithm          string        `json:"algorithm"`
	ProjectionRevision int64         `json:"projection_revision"`
	GeneratedAt        string        `json:"generated_at,omitempty"`
	Grouping           string        `json:"grouping,omitempty"`
	Years              []int         `json:"years"`
	Bounds             *BoughBounds  `json:"bounds,omitempty"`
	Branches           []BoughBranch `json:"branches"`
	Moss               []BoughMoss   `json:"moss"`
	Labels             []BoughLabel  `json:"labels"`
	Points             []MapPoint    `json:"points"`
	Links              []MapLink     `json:"links"`
	DisabledReason     string        `json:"disabled_reason,omitempty"`
}

type CreateNote struct {
	Content             string                  `json:"content"`
	Attachments         []CreateAttachment      `json:"attachments,omitempty"`
	UploadedAttachments []UploadedAttachmentRef `json:"uploaded_attachments,omitempty"`
}

type CreateAttachment struct {
	Filename string `json:"filename"`
	Type     string `json:"type"`
	Content  []byte `json:"content"`
}

type SearchRequest struct {
	Query           string   `json:"query" jsonschema:"Search text, 1 to 256 Unicode characters"`
	Mode            string   `json:"mode,omitempty" jsonschema:"hybrid (default), keyword, or semantic"`
	Tags            []string `json:"tags,omitempty" jsonschema:"Exact tags, all required"`
	State           string   `json:"state,omitempty" jsonschema:"NORMAL (default), ARCHIVED, or ALL"`
	Limit           int      `json:"limit,omitempty" jsonschema:"Maximum notes, default 10, range 1 to 20"`
	IncludeArchived bool     `json:"include_archived,omitempty"`

	createdFrom  *time.Time
	createdUntil *time.Time
}

type SearchMatch struct {
	Ordinal   int      `json:"ordinal"`
	ByteStart int      `json:"byte_start"`
	ByteEnd   int      `json:"byte_end"`
	LineStart int      `json:"line_start"`
	LineEnd   int      `json:"line_end"`
	Content   string   `json:"content"`
	Signals   []string `json:"signals"`
}

type SearchHit struct {
	Note    Note          `json:"note"`
	Score   float64       `json:"score"`
	Matches []SearchMatch `json:"matches"`
}

type SearchSemantic struct {
	Used   bool   `json:"used"`
	Reason string `json:"reason"`
}

type SearchResponse struct {
	Query    string         `json:"query"`
	Mode     string         `json:"mode"`
	Results  []SearchHit    `json:"results"`
	Semantic SearchSemantic `json:"semantic"`
}

type RelatedRequest struct {
	Name            string   `json:"name" jsonschema:"Source Memos resource name, such as memos/abc"`
	Tags            []string `json:"tags,omitempty" jsonschema:"Exact candidate tags, all required"`
	State           string   `json:"state,omitempty" jsonschema:"Candidate state: NORMAL (default), ARCHIVED, or ALL"`
	Limit           int      `json:"limit,omitempty" jsonschema:"Maximum related notes, default 10, range 1 to 20"`
	IncludeArchived bool     `json:"include_archived,omitempty"`
}

type RelatedResponse struct {
	Source   Note           `json:"source"`
	Results  []SearchHit    `json:"results"`
	Semantic SearchSemantic `json:"semantic"`
}

type WalkRequest struct {
	Name            string   `json:"name,omitempty" jsonschema:"Source memo; optional for a random start"`
	Mode            string   `json:"mode,omitempty" jsonschema:"continue (default) selects a random semantic neighbor; random selects a starting note"`
	Path            []string `json:"path,omitempty" jsonschema:"Visited memo resources; no fixed item limit"`
	IncludeArchived bool     `json:"include_archived,omitempty"`
}

type WalkResponse struct {
	Mode      string     `json:"mode"`
	Item      *SearchHit `json:"item"`
	Path      []string   `json:"path"`
	Exhausted bool       `json:"exhausted"`
	Warnings  []string   `json:"warnings"`
}

func (m Memo) Note(settings Settings) Note {
	noteURL := "/notes/" + strings.TrimPrefix(m.Name, "memos/")
	if settings.Memos.PublicURL != "" {
		noteURL = settings.Memos.PublicURL + "/" + m.Name
	}
	return Note{
		InstanceID:  settings.Memos.InstanceID,
		Name:        m.Name,
		Creator:     m.Creator,
		State:       m.State,
		Pinned:      m.Pinned,
		Visibility:  m.Visibility,
		Content:     m.Content,
		Tags:        m.Tags,
		Attachments: m.Attachments,
		CreateTime:  m.CreateTime,
		UpdateTime:  m.UpdateTime,
		SourceHash:  m.SourceHash,
		Revision:    m.Revision,
		URL:         noteURL,
	}
}

type Job struct {
	ID          string         `json:"id"`
	InstanceID  string         `json:"instance_id"`
	Kind        string         `json:"kind"`
	Mode        string         `json:"mode"`
	Status      string         `json:"status"`
	Attempts    int            `json:"attempts"`
	AvailableAt float64        `json:"available_at"`
	LeaseUntil  *float64       `json:"lease_until"`
	CreatedAt   string         `json:"created_at"`
	StartedAt   *string        `json:"started_at"`
	CompletedAt *string        `json:"completed_at"`
	LastError   *string        `json:"last_error"`
	Result      map[string]any `json:"result"`
}

type JobCount struct {
	Status string `json:"status"`
	Count  int    `json:"count"`
}

type ClientModelStatus struct {
	Enabled    bool   `json:"enabled"`
	Configured bool   `json:"configured"`
	Protocol   string `json:"protocol"`
	Model      string `json:"model"`
}

type ClientModels struct {
	Version     int64              `json:"version"`
	Embedding   ClientModelStatus  `json:"embedding"`
	IndexStatus string             `json:"index_status"`
	VectorIndex *VectorIndexStatus `json:"vector_index"`
}

type ClientModelCheck struct {
	Version    int64  `json:"version"`
	Status     string `json:"status"`
	DurationMS int64  `json:"duration_ms"`
}

type SyncStatus struct {
	InstanceID      string             `json:"instance_id"`
	Watermark       *string            `json:"watermark"`
	LastIncremental *string            `json:"last_incremental"`
	LastFull        *string            `json:"last_full"`
	SourceOK        bool               `json:"source_ok"`
	IndexGeneration string             `json:"index_generation"`
	UpstreamVersion *string            `json:"upstream_version"`
	LastError       *string            `json:"last_error"`
	UpdatedAt       string             `json:"updated_at"`
	Counts          map[string]int     `json:"counts"`
	Jobs            []JobCount         `json:"jobs"`
	VectorIndex     *VectorIndexStatus `json:"vector_index,omitempty"`
}

func decodeMemo(data []byte) (Memo, error) {
	var memo Memo
	err := json.Unmarshal(data, &memo)
	return memo, err
}
