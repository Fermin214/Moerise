package moerise

import (
	"archive/zip"
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"mime"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

const (
	maxTransferEntry          = 64 << 20
	maxTransferDirectory      = 16 << 20
	maxTransferEntries        = 20_000
	maxTransferManifest       = 8 << 20
	maxTransferHTML           = 32 << 20
	maxTransferMarkdown       = 4 << 20
	maxTransferMetadata       = 8 << 20
	maxTransferRelationTokens = 20_000
)
const importPreviewLifetime = time.Hour

type transferManifest struct {
	Format     int    `json:"format"`
	Kind       string `json:"kind"`
	InstanceID string `json:"instance_id"`
	AuthorID   string `json:"author_id"`
	CreatedAt  string `json:"created_at"`
}

type transferHeader struct {
	ID          string         `yaml:"id"`
	Created     string         `yaml:"created_at"`
	Updated     string         `yaml:"updated_at"`
	State       string         `yaml:"state"`
	Visibility  string         `yaml:"visibility"`
	Pinned      bool           `yaml:"pinned"`
	Tags        []string       `yaml:"tags"`
	Attachments []transferFile `yaml:"attachments,omitempty"`
}

type transferFile struct {
	Name      string `yaml:"id"`
	Path      string `yaml:"path"`
	Filename  string `yaml:"filename"`
	MediaType string `yaml:"media_type"`
	Size      int64  `yaml:"size"`
	SHA256    string `yaml:"sha256"`
	CreatedAt string `yaml:"created_at"`
}

type transferMetadata struct {
	Name       string          `json:"name"`
	Relations  json.RawMessage `json:"relations"`
	Extras     json.RawMessage `json:"extras"`
	SourceKind string          `json:"source_kind"`
	SourceMeta json.RawMessage `json:"source_meta,omitempty"`
}

type importSourceID struct {
	Format string `json:"format"`
	Origin string `json:"origin"`
	Name   string `json:"name"`
}

type importPackage struct {
	manifest transferManifest
	format   string
	entries  map[string]*zip.File
	paths    []string
	rawPath  string
	origin   string
	meta     map[string]transferMetadata
	warnings []string
	memos    memosZipManifest
}

type previewRecord struct {
	Session string    `json:"session"`
	Format  string    `json:"format"`
	Expires time.Time `json:"expires_at"`
}

type finishImportRequest struct {
	ID       string `json:"preview_id"`
	KeepBoth bool   `json:"keep_both,omitempty"`
}

type importConflict struct {
	Name   string `json:"name"`
	Reason string `json:"reason"`
}

type importSummary struct {
	PreviewID   string           `json:"preview_id,omitempty"`
	Format      string           `json:"format"`
	Notes       int              `json:"notes"`
	Attachments int              `json:"attachments"`
	Created     int              `json:"created"`
	Skipped     int              `json:"skipped"`
	Conflicts   []importConflict `json:"conflicts"`
	Warnings    []string         `json:"warnings"`
}

func (s *Store) transferDirectory() string {
	return filepath.Join(s.Settings.StateDir, ".transfer-tmp")
}

func (s *Store) resetTransfers() error {
	if err := os.RemoveAll(s.transferDirectory()); err != nil {
		return err
	}
	return os.MkdirAll(s.transferDirectory(), 0700)
}

func readImportPreview(dir string) (previewRecord, error) {
	var preview previewRecord
	record, err := os.ReadFile(filepath.Join(dir, "preview.json"))
	if err != nil {
		return preview, err
	}
	err = json.Unmarshal(record, &preview)
	return preview, err
}

func (s *Store) cleanupImportPreviews(now time.Time) error {
	root := s.transferDirectory()
	entries, err := os.ReadDir(root)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		name := entry.Name()
		if !entry.IsDir() || !strings.HasPrefix(name, "import-") ||
			strings.HasSuffix(name, "-processing") {
			continue
		}
		dir := filepath.Join(root, name)
		preview, err := readImportPreview(dir)
		if err != nil || now.Before(preview.Expires) {
			continue
		}
		expired := filepath.Join(root, ".expired-"+name)
		if err := os.Rename(dir, expired); errors.Is(err, os.ErrNotExist) {
			continue
		} else if err != nil {
			return err
		}
		if err := os.RemoveAll(expired); err != nil {
			return err
		}
	}
	return nil
}

func writeZipJSON(archive *zip.Writer, name string, data any) error {
	output, err := archive.Create(name)
	if err != nil {
		return err
	}
	return json.NewEncoder(output).Encode(data)
}

func uploadArchiveName(file storedAttachment) string {
	base := strings.NewReplacer("%", "_", ":", "_").Replace(file.Filename)
	return "attachments/" + path.Base(file.Name) + "-" + base
}

func zipNotePath(note storedNote) string {
	created, _ := time.Parse(time.RFC3339Nano, note.CreateTime)
	return "notes/" + created.Format("2006") + "/" + created.Format(time.DateOnly) + "-" + path.Base(note.Name) + ".md"
}

func (s *Store) exportZip(ctx context.Context, output io.Writer) error {
	temp, err := os.MkdirTemp(s.transferDirectory(), "export-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(temp)
	s.attachmentMu.RLock()
	defer s.attachmentMu.RUnlock()
	snapshot := filepath.Join(temp, "state.sqlite3")
	if _, err := s.state.ExecContext(ctx, "VACUUM INTO ?", snapshot); err != nil {
		return err
	}
	db, err := openDB(snapshot, true)
	if err != nil {
		return err
	}
	defer db.Close()
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	names, paths, err := exportNotePaths(ctx, db, instance, author)
	if err != nil {
		return err
	}
	origins, err := readTransferOrigins(ctx, db, instance, s.Settings.Web.PublicOrigin)
	if err != nil {
		return err
	}
	files, err := exportFilePaths(ctx, db, instance, author, paths)
	if err != nil {
		return err
	}
	export := transferExport{paths: paths, files: files, origins: origins}
	metadata, err := s.checkExportZip(ctx, db, names, export)
	if err != nil || output == nil {
		return err
	}
	archive := zip.NewWriter(output)
	if err := writeZipJSON(archive, "manifest.json", transferManifest{2, "moerise-zip", instance, author, nowText()}); err != nil {
		return err
	}
	if err := s.exportNotes(ctx, db, archive, names, export); err != nil {
		return err
	}
	entry, err := archive.Create("metadata/notes.json")
	if err != nil {
		return err
	}
	if _, err := metadata.WriteTo(entry); err != nil {
		return err
	}
	return archive.Close()
}

func transferExportLimit(message string) error {
	return failure("EXPORT_LIMIT_EXCEEDED", message+". Use backup and restore for a complete migration.", 422, false)
}

func exportNotePaths(ctx context.Context, db *sql.DB, instance, author string) ([]string, map[string]string, error) {
	rows, err := db.QueryContext(ctx, `SELECT name,create_time FROM notes WHERE instance_id=? AND user_name=? AND state<>'DELETED' ORDER BY create_time,name`, instance, author)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	names := []string{}
	paths := map[string]string{}
	for rows.Next() {
		var note storedNote
		if err := rows.Scan(&note.Name, &note.CreateTime); err != nil {
			return nil, nil, err
		}
		names = append(names, note.Name)
		paths[note.Name] = zipNotePath(note)
		if len(names)+2 > maxTransferEntries {
			return nil, nil, transferExportLimit("The notes exceed the ZIP limit of 20000 entries")
		}
	}
	return names, paths, rows.Err()
}

type transferExport struct {
	paths   map[string]string
	files   map[string]transferFilePath
	origins transferOrigins
}

func (s *Store) checkExportZip(ctx context.Context, db *sql.DB, names []string, export transferExport) (*bytes.Buffer, error) {
	members := map[string]bool{"manifest.json": true, "metadata/notes.json": true}
	const maxDirectoryHeader = 46 + 28
	directorySize := 2*maxDirectoryHeader + len("manifest.json") + len("metadata/notes.json")
	checkMember := func(name string) error {
		if !fs.ValidPath(name) || strings.ContainsAny(name, "\\:\x00") || members[name] {
			return transferExportLimit(fmt.Sprintf("ZIP contains an invalid or duplicate entry %s", name))
		}
		if len(members) >= maxTransferEntries {
			return transferExportLimit("The notes and attachments exceed the ZIP limit of 20000 entries")
		}
		members[name] = true
		directorySize += maxDirectoryHeader + len(name)
		if directorySize > maxTransferDirectory {
			return transferExportLimit("ZIP central directory exceeds 16 MiB")
		}
		return nil
	}
	var metadata bytes.Buffer
	metadata.WriteByte('[')
	snapshot := Store{state: db, Settings: s.Settings}
	for index, name := range names {
		note, err := snapshot.readNativeNote(ctx, name)
		if err != nil {
			return nil, err
		}
		raw, body, err := export.markdown(note)
		if err != nil {
			return nil, err
		}
		if len(raw)+len(body)+len("---\n---\n") > maxTransferMarkdown {
			return nil, transferExportLimit(fmt.Sprintf("Note %s exceeds the 4 MiB Markdown entry limit", name))
		}
		if err := checkMember(export.paths[name]); err != nil {
			return nil, err
		}
		for _, file := range note.Files {
			if err := checkMember(uploadArchiveName(file)); err != nil {
				return nil, err
			}
		}
		item := transferMetadata{Name: note.Name, Relations: canonicalJSON(note.Relations),
			Extras: json.RawMessage(note.Extras), SourceKind: note.SourceKind}
		if err := checkTransferRelations(item.Relations); err != nil {
			return nil, transferExportLimit(fmt.Sprintf("Note %s: %s", name, err))
		}
		if note.SourceMeta.Valid {
			item.SourceMeta = json.RawMessage(note.SourceMeta.String)
		}
		if len(item.Relations)+len(item.Extras)+len(item.SourceMeta) > maxTransferMetadata-metadata.Len() {
			return nil, transferExportLimit(fmt.Sprintf("ZIP note metadata exceeds 8 MiB at note %s", name))
		}
		encoded, err := json.Marshal(item)
		if err != nil {
			return nil, err
		}
		if index > 0 {
			metadata.WriteByte(',')
		}
		if metadata.Len()+len(encoded)+1 > maxTransferMetadata {
			return nil, transferExportLimit(fmt.Sprintf("ZIP note metadata exceeds 8 MiB at note %s", name))
		}
		metadata.Write(encoded)
	}
	metadata.WriteByte(']')
	return &metadata, nil
}

func (s *Store) exportNotes(ctx context.Context, db *sql.DB, archive *zip.Writer, names []string, export transferExport) error {
	snapshot := Store{state: db, Settings: s.Settings}
	for _, name := range names {
		note, err := snapshot.readNativeNote(ctx, name)
		if err != nil {
			return err
		}
		raw, body, err := export.markdown(note)
		if err != nil {
			return err
		}
		output, err := archive.Create(export.paths[name])
		if err != nil {
			return err
		}
		if _, err := fmt.Fprintf(output, "---\n%s---\n%s", raw, body); err != nil {
			return err
		}
		for _, file := range note.Files {
			if err := s.exportAttachment(ctx, archive, uploadArchiveName(file), file); err != nil {
				return err
			}
		}
	}
	return nil
}

func (export transferExport) markdown(note *storedNote) ([]byte, string, error) {
	header := transferHeader{ID: note.Name, Created: note.CreateTime, Updated: note.UpdateTime, State: note.State,
		Visibility: note.Visibility, Pinned: note.Pinned, Tags: note.Tags}
	for _, file := range note.Files {
		header.Attachments = append(header.Attachments, transferFile{file.Name, "../../" + uploadArchiveName(file),
			file.Filename, file.MediaType, file.Size, file.SHA256, file.CreatedAt})
	}
	raw, err := yaml.Marshal(header)
	if err != nil {
		return nil, "", err
	}
	body := rewriteTransferLinks(note.Content, func(raw string, _ bool) string {
		target, file := export.origins.target(raw)
		member := export.paths[target]
		if file != "" {
			member = ""
			if entry := export.files[file]; target == "" || target == entry.note {
				member = entry.path
			}
		}
		if member == "" {
			return ""
		}
		return transferRelativeLink(export.paths[note.Name], member)
	})
	return raw, body, nil
}

type transferFilePath struct {
	note, path string
}

func exportFilePaths(ctx context.Context, db *sql.DB, instance, author string, notes map[string]string) (map[string]transferFilePath, error) {
	rows, err := db.QueryContext(ctx, `SELECT name,filename,memo_name FROM note_attachments WHERE instance_id=? AND user_name=? AND deleted_at IS NULL`, instance, author)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	files := map[string]transferFilePath{}
	for rows.Next() {
		var file storedAttachment
		var note string
		if err := rows.Scan(&file.Name, &file.Filename, &note); err != nil {
			return nil, err
		}
		if notes[note] != "" {
			files[file.Name] = transferFilePath{note, uploadArchiveName(file)}
			if len(notes)+len(files)+2 > maxTransferEntries {
				return nil, transferExportLimit("The notes and attachments exceed the ZIP limit of 20000 entries")
			}
		}
	}
	return files, rows.Err()
}

func (s *Store) exportAttachment(ctx context.Context, archive *zip.Writer, member string, file storedAttachment) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if !validSourceHash(file.Key) {
		return errors.New("invalid attachment storage key")
	}
	input, err := os.Open(filepath.Join(s.attachmentDirectory(), file.Key))
	if err != nil {
		return err
	}
	defer input.Close()
	output, err := archive.CreateHeader(&zip.FileHeader{Name: member, Method: zip.Store})
	if err != nil {
		return err
	}
	size, err := io.Copy(output, sessionReader{input, ctx})
	if err == nil && size != file.Size {
		return errors.New("attachment size differs from note metadata")
	}
	return err
}

func openImportPackage(filename, kind string, maxBytes int64) (*importPackage, func(), error) {
	result := &importPackage{format: kind, rawPath: filename, warnings: []string{}}
	file, err := os.Open(filename)
	if err != nil {
		return nil, nil, err
	}
	closePackage := func() { _ = file.Close() }
	info, err := file.Stat()
	if err != nil {
		closePackage()
		return nil, nil, err
	}
	if err := checkTransferDirectory(file, info.Size()); err != nil {
		closePackage()
		if errors.Is(err, zip.ErrFormat) && kind == "flomo" {
			if info.Size() > maxTransferHTML {
				return nil, nil, transferTextLimit("flomo HTML", maxTransferHTML)
			}
			result.warnings = append(result.warnings, "flomo_html")
			return result, func() {}, nil
		}
		return nil, nil, err
	}
	archive, err := zip.NewReader(file, info.Size())
	if err != nil {
		closePackage()
		return nil, nil, errors.New("invalid ZIP archive")
	}
	if err := result.indexArchive(archive.File, maxBytes); err != nil {
		closePackage()
		return nil, nil, err
	}
	if result.format == "markdown-zip" {
		result.origin, err = fileHash(filename)
		if err != nil {
			closePackage()
			return nil, nil, err
		}
	}
	return result, closePackage, nil
}

func checkTransferDirectory(file io.ReaderAt, size int64) error {
	const endSize = 22
	order := binary.LittleEndian
	for _, window := range [...]int64{1024, 65 * 1024} {
		tail := make([]byte, min(window, size))
		offset := size - int64(len(tail))
		if len(tail) < endSize {
			break
		}
		if _, err := file.ReadAt(tail, offset); err != nil {
			return err
		}
		for pos := len(tail) - endSize; pos >= 0; pos-- {
			end := tail[pos:]
			if order.Uint32(end) != 0x06054b50 {
				continue
			}
			if int(order.Uint16(end[20:])) > len(end)-endSize {
				break
			}
			count, length, start := uint64(order.Uint16(end[10:])), uint64(order.Uint32(end[12:])), uint64(order.Uint32(end[16:]))
			directoryEnd := offset + int64(pos)
			if count == 0xffff || length == 0xffffffff || start == 0xffffffff {
				return checkTransferDirectory64(file, directoryEnd)
			}
			return checkTransferDirectoryEntries(file, directoryEnd, count, length, start)
		}
		if offset == 0 {
			break
		}
	}
	return zip.ErrFormat
}

func checkTransferDirectory64(file io.ReaderAt, directoryEnd int64) error {
	var locator [20]byte
	var end [56]byte
	order := binary.LittleEndian
	offset := directoryEnd - int64(len(locator))
	invalid := errors.New("invalid ZIP64 directory")
	if offset < int64(len(end)) {
		return invalid
	}
	if _, err := file.ReadAt(locator[:], offset); err != nil ||
		order.Uint32(locator[:]) != 0x07064b50 || order.Uint32(locator[4:]) != 0 || order.Uint32(locator[16:]) != 1 {
		return invalid
	}
	position := order.Uint64(locator[8:])
	if position > uint64(offset-int64(len(end))) {
		return invalid
	}
	if _, err := file.ReadAt(end[:], int64(position)); err != nil || order.Uint32(end[:]) != 0x06064b50 {
		return invalid
	}
	return checkTransferDirectoryEntries(file, int64(position), order.Uint64(end[32:]), order.Uint64(end[40:]), order.Uint64(end[48:]))
}

func checkTransferDirectoryEntries(file io.ReaderAt, end int64, count, length, start uint64) error {
	if count > maxTransferEntries {
		return errors.New("ZIP contains more than 20000 entries")
	}
	if length > maxTransferDirectory {
		return errors.New("ZIP central directory exceeds 16 MiB")
	}
	invalid := errors.New("invalid ZIP central directory")
	if length > uint64(end) || start > uint64(end)-length {
		return invalid
	}
	offset := end - int64(length)
	order := binary.LittleEndian
	var header [46]byte
	if start < uint64(offset) {
		if _, err := file.ReadAt(header[:4], int64(start)); err == nil && order.Uint32(header[:]) == 0x02014b50 {
			return invalid
		}
	}
	for range count {
		if end-offset < int64(len(header)) {
			return invalid
		}
		if _, err := file.ReadAt(header[:], offset); err != nil || order.Uint32(header[:]) != 0x02014b50 {
			return invalid
		}
		offset += int64(len(header)) + int64(order.Uint16(header[28:])) + int64(order.Uint16(header[30:])) + int64(order.Uint16(header[32:]))
	}
	if offset != end {
		return invalid
	}
	return nil
}

func (p *importPackage) indexArchive(files []*zip.File, maxBytes int64) error {
	if len(files) > maxTransferEntries {
		return errors.New("ZIP contains more than 20000 entries")
	}
	p.entries = make(map[string]*zip.File, len(files))
	seen := make(map[string]bool, len(files))
	var total uint64
	for _, file := range files {
		name := strings.TrimSuffix(file.Name, "/")
		if name == "." || !fs.ValidPath(name) || strings.ContainsAny(name, "\\:\x00") || seen[name] {
			return errors.New("ZIP contains an invalid or duplicate path")
		}
		seen[name] = true
		if file.Mode().IsDir() {
			continue
		}
		if !file.Mode().IsRegular() || file.UncompressedSize64 > maxTransferEntry ||
			file.UncompressedSize64 > uint64(maxBytes)-total {
			return errors.New("ZIP contains a special file or exceeds the expansion limit")
		}
		total += file.UncompressedSize64
		p.entries[name] = file
		p.paths = append(p.paths, name)
	}
	slices.Sort(p.paths)
	if manifest := p.entries["manifest.json"]; manifest != nil {
		data, err := readLimitedZipEntry(manifest, maxTransferManifest)
		if err != nil {
			return err
		}
		_ = json.Unmarshal(data, &p.manifest)
		_ = json.Unmarshal(data, &p.memos)
	}
	if p.format == "" || p.format == "auto" {
		switch {
		case p.manifest.Kind == "moerise-zip":
			p.format = "moerise-zip"
		case p.memos.Format == "memos-export" || p.memos.Format == "memos-archive":
			p.format = "memos-zip"
		case slices.ContainsFunc(p.paths, func(name string) bool { return strings.HasSuffix(strings.ToLower(name), ".html") }):
			p.format = "flomo"
		default:
			p.format = "markdown-zip"
		}
	}
	switch p.format {
	case "moerise-zip":
		if p.manifest.Kind != "moerise-zip" || p.manifest.Format != 2 ||
			!instancePattern.MatchString(p.manifest.InstanceID) || !userPattern.MatchString(p.manifest.AuthorID) {
			return errors.New("invalid Moerise ZIP manifest")
		}
		if err := p.readTransferMetadata(p.entries["metadata/notes.json"]); err != nil {
			return err
		}
	case "memos-zip":
		if (p.memos.Format != "memos-export" && p.memos.Format != "memos-archive") ||
			!strings.HasPrefix(p.memos.FormatVersion, "1.") || p.memos.Scope.User.Username == "" {
			return errors.New("invalid Memos ZIP manifest")
		}
		p.warnings = append(p.warnings, "memos_metadata")
	case "markdown-zip":
		p.warnings = append(p.warnings, "markdown_metadata")
	case "flomo":
		p.warnings = append(p.warnings, "flomo_html")
	default:
		return errors.New("unsupported import format")
	}
	return nil
}

func (p *importPackage) readTransferMetadata(member *zip.File) error {
	input, err := openLimitedZipEntry(member, maxTransferMetadata)
	if err != nil {
		return err
	}
	defer input.Close()
	decoder := json.NewDecoder(io.LimitReader(input, maxTransferMetadata+1))
	invalid := errors.New("invalid or duplicate Moerise note metadata")
	if token, err := decoder.Token(); err != nil || token != json.Delim('[') {
		return invalid
	}
	p.meta = make(map[string]transferMetadata)
	for decoder.More() {
		if len(p.meta) >= maxTransferEntries {
			return errors.New("Moerise note metadata contains more than 20000 records")
		}
		var item transferMetadata
		if err := decoder.Decode(&item); err != nil || !memoPattern.MatchString(item.Name) ||
			!json.Valid(item.Relations) || !json.Valid(item.Extras) || p.meta[item.Name].Name != "" {
			return invalid
		}
		if err := checkTransferRelations(item.Relations); err != nil {
			return fmt.Errorf("%s: %w", item.Name, err)
		}
		p.meta[item.Name] = item
	}
	if token, err := decoder.Token(); err != nil || token != json.Delim(']') {
		return invalid
	}
	if _, err := decoder.Token(); err != io.EOF {
		return invalid
	}
	return nil
}

func checkTransferRelations(data []byte) error {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	for count := 0; ; count++ {
		if _, err := decoder.Token(); err != nil {
			if errors.Is(err, io.EOF) {
				return nil
			}
			return err
		}
		if count >= maxTransferRelationTokens {
			return errors.New("note relations exceed the 20000-token limit")
		}
	}
}

func openLimitedZipEntry(member *zip.File, limit int64) (io.ReadCloser, error) {
	if member == nil {
		return nil, errors.New("required ZIP entry is missing")
	}
	if member.UncompressedSize64 > uint64(limit) {
		return nil, transferTextLimit(member.Name, limit)
	}
	return member.Open()
}

func readLimitedZipEntry(member *zip.File, limit int64) ([]byte, error) {
	input, err := openLimitedZipEntry(member, limit)
	if err != nil {
		return nil, err
	}
	defer input.Close()
	return readTransferText(input, member.Name, limit)
}

func readTransferText(input io.Reader, name string, limit int64) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(input, limit+1))
	if int64(len(data)) > limit {
		return nil, transferTextLimit(name, limit)
	}
	return data, err
}

func transferTextLimit(name string, limit int64) error {
	return fmt.Errorf("%s exceeds the %d MiB text limit", name, limit>>20)
}

func parseTransferMarkdown(data []byte) (transferHeader, string, error) {
	header := transferHeader{}
	newline := bytes.IndexByte(data, '\n')
	if newline < 0 || string(bytes.TrimSuffix(data[:newline], []byte("\r"))) != "---" {
		return header, string(data), nil
	}
	reader := bufio.NewReader(bytes.NewReader(data[newline+1:]))
	var yamlData bytes.Buffer
	for {
		line, err := reader.ReadBytes('\n')
		if err != nil {
			return header, string(data), nil
		}
		if strings.TrimRight(string(line), "\r\n") == "---" {
			break
		}
		yamlData.Write(line)
	}
	if err := yaml.Unmarshal(yamlData.Bytes(), &header); err != nil {
		return header, "", err
	}
	content, err := io.ReadAll(reader)
	return header, string(content), err
}

func transferTime(date, fallback string) string {
	for _, format := range []string{time.RFC3339Nano, "2006-01-02 15:04:05", time.DateOnly} {
		if stamp, err := time.Parse(format, date); err == nil {
			return stamp.UTC().Format("2006-01-02T15:04:05.000000+00:00")
		}
	}
	return fallback
}

type importNote struct {
	note   storedNote
	source importSourceID
	files  []transferFile
}

func (p *importPackage) markdownNote(member string, data []byte) (importNote, error) {
	header, content, err := parseTransferMarkdown(data)
	if err != nil {
		return importNote{}, err
	}
	if header.ID != "" && !strings.Contains(header.ID, "/") {
		header.ID = "memos/" + header.ID
	}
	identity := header.ID
	if !memoPattern.MatchString(identity) {
		identity = "memos/" + hashBytes([]byte(member))[:32]
	}
	created := transferTime(header.Created, nativeNoteTime())
	state := "NORMAL"
	if strings.EqualFold(header.State, "ARCHIVED") {
		state = "ARCHIVED"
	}
	visibility := "PRIVATE"
	if p.format == "moerise-zip" && header.Visibility != "" {
		visibility = header.Visibility
	}
	tags := header.Tags
	if tags == nil {
		tags = nativeTags(content)
	}
	note := storedNote{Memo: Memo{Name: identity, Content: content, State: state, Visibility: visibility,
		CreateTime: created, UpdateTime: transferTime(header.Updated, created), Pinned: header.Pinned, Tags: tags,
		Relations: []map[string]any{}}, Extras: "{}", SourceKind: "import"}
	if p.format == "moerise-zip" {
		meta, ok := p.meta[identity]
		if !ok || !memoPattern.MatchString(header.ID) {
			return importNote{}, errors.New("Moerise note is missing its metadata")
		}
		if err := json.Unmarshal(meta.Relations, &note.Relations); err != nil {
			return importNote{}, err
		}
		note.Extras = string(meta.Extras)
	}
	origin := p.origin
	if p.format == "moerise-zip" {
		origin = p.manifest.InstanceID
	}
	return importNote{note, importSourceID{p.format, origin, identity}, header.Attachments}, nil
}

func (p *importPackage) eachNote(ctx context.Context, consume func(string, importNote) error) error {
	if p.format == "flomo" {
		return p.eachFlomoNote(ctx, consume)
	}
	if p.format == "memos-zip" {
		return p.eachMemosNote(ctx, consume)
	}
	seen := map[string]bool{}
	for _, name := range p.paths {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !strings.EqualFold(path.Ext(name), ".md") || (p.format == "moerise-zip" && !strings.HasPrefix(name, "notes/")) {
			continue
		}
		data, err := readLimitedZipEntry(p.entries[name], maxTransferMarkdown)
		if err != nil {
			return err
		}
		item, err := p.markdownNote(name, data)
		if err != nil {
			return fmt.Errorf("%s: %w", name, err)
		}
		if seen[item.note.Name] {
			return errors.New("archive includes duplicate note IDs")
		}
		seen[item.note.Name] = true
		p.addReferencedFiles(name, &item)
		if err := consume(name, item); err != nil {
			return err
		}
	}
	if p.format == "moerise-zip" && len(seen) != len(p.meta) {
		return errors.New("ZIP is missing one or more Moerise note bodies")
	}
	if len(seen) == 0 && p.format != "moerise-zip" {
		return errors.New("archive contains no Markdown notes")
	}
	return nil
}

func (p *importPackage) memberForAttachment(notePath string, file transferFile) (*zip.File, error) {
	name := path.Clean(path.Join(path.Dir(notePath), file.Path))
	if path.IsAbs(file.Path) || !fs.ValidPath(name) || strings.ContainsAny(file.Path, "\\:\x00") {
		return nil, errors.New("invalid import attachment path")
	}
	if (p.format == "moerise-zip" || p.format == "memos-zip") && !strings.HasPrefix(name, "attachments/") {
		return nil, errors.New("invalid Moerise attachment path")
	}
	member := p.entries[name]
	if member == nil || !safeAttachmentFilename(file.Filename) || !attachmentPattern.MatchString(file.Name) {
		return nil, errors.New("invalid or missing import attachment")
	}
	if file.SHA256 != "" && !validSourceHash(file.SHA256) {
		return nil, errors.New("invalid import attachment checksum")
	}
	return member, nil
}

func (s *Store) importFiles(ctx context.Context, pkg *importPackage, notePath string, item importNote, persist bool) ([]storedAttachment, error) {
	files := make([]storedAttachment, 0, len(item.files))
	for _, file := range item.files {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		member, err := pkg.memberForAttachment(notePath, file)
		if err != nil {
			return nil, err
		}
		size := int64(member.UncompressedSize64)
		if (pkg.format == "moerise-zip" || pkg.format == "memos-zip") && (file.SHA256 == "" || file.Size != size) {
			return nil, errors.New("attachment size or checksum does not match the archive record")
		}
		input, err := member.Open()
		if err != nil {
			return nil, err
		}
		var key string
		if persist {
			key, size, err = s.saveAttachmentBlob(input, maxTransferEntry, file.SHA256)
		} else {
			digest := sha256.New()
			size, err = io.Copy(digest, io.LimitReader(input, maxTransferEntry+1))
			key = hex.EncodeToString(digest.Sum(nil))
		}
		if err := errors.Join(err, input.Close()); err != nil {
			return nil, err
		}
		if size != int64(member.UncompressedSize64) || file.SHA256 != "" && file.SHA256 != key {
			return nil, errors.New("attachment size or SHA-256 does not match")
		}
		media, _, err := mime.ParseMediaType(file.MediaType)
		if err != nil {
			media = "application/octet-stream"
		}
		files = append(files, storedAttachment{file.Name, file.Filename, media, size, key, key, transferTime(file.CreatedAt, item.note.CreateTime)})
	}
	return files, nil
}

type importQuery interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

type importPlan struct {
	name, collision string
	skip            bool
	files           []storedAttachment
	candidates      []importCandidate
	assigned        map[string]string
}

type importCandidate struct {
	name    string
	matched map[string]string
	digests []string
}

func (s *Store) findImportTargets(ctx context.Context, db importQuery, item importNote, plan *importPlan) error {
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	id := string(canonicalJSON(item.source))
	rows, err := db.QueryContext(ctx, `SELECT name,source_meta_json FROM notes
		WHERE instance_id=? AND user_name=? AND (name=? OR source_meta_json=?)
		ORDER BY name=? DESC,name`, instance, author, item.note.Name, id, item.note.Name)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		var meta sql.NullString
		if err := rows.Scan(&name, &meta); err != nil {
			return err
		}
		if meta.Valid && meta.String == id ||
			item.source.Format == "moerise-zip" && item.source.Origin == instance && name == item.note.Name {
			plan.candidates = append(plan.candidates, importCandidate{name: name})
		} else {
			plan.collision = name
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for index := range plan.candidates {
		if err := s.matchImportFiles(ctx, db, &plan.candidates[index], plan.files); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) matchImportFiles(ctx context.Context, db importQuery, candidate *importCandidate, files []storedAttachment) error {
	rows, err := db.QueryContext(ctx, `SELECT name,filename,sha256 FROM note_attachments
		WHERE instance_id=? AND user_name=? AND memo_name=? ORDER BY name`, s.Settings.Memos.InstanceID, s.Settings.Memos.User, candidate.name)
	if err != nil {
		return err
	}
	defer rows.Close()
	var saved []storedAttachment
	for rows.Next() {
		var file storedAttachment
		if err := rows.Scan(&file.Name, &file.Filename, &file.SHA256); err != nil {
			return err
		}
		saved = append(saved, file)
		candidate.digests = append(candidate.digests, file.SHA256)
	}
	slices.Sort(candidate.digests)
	candidate.matched = map[string]string{}
	used := map[string]bool{}
	for _, file := range files {
		for _, current := range saved {
			if file.Name == current.Name && file.SHA256 == current.SHA256 {
				candidate.matched[file.Name], used[current.Name] = current.Name, true
				break
			}
		}
	}
	for _, file := range files {
		if candidate.matched[file.Name] != "" {
			continue
		}
		for _, current := range saved {
			if !used[current.Name] && file.SHA256 == current.SHA256 && file.Filename == current.Filename {
				candidate.matched[file.Name], used[current.Name] = current.Name, true
				break
			}
		}
	}
	return rows.Err()
}

func rewriteImportedContent(member string, item importNote, paths map[string]string, files map[string]transferFilePath, replace func(string, string) string) string {
	return rewriteTransferLinks(item.note.Content, func(raw string, _ bool) string {
		noteName, file := (transferOrigins{}).target(raw)
		if relative := zipRelativeTarget(member, raw); relative != "" {
			noteName = paths[relative]
			if entry, ok := files[item.note.Name+"\x00"+relative]; ok {
				noteName, file = entry.note, entry.path
			} else if entry, ok := files[relative]; ok {
				noteName, file = entry.note, entry.path
			}
		}
		if noteName == "" && file != "" {
			noteName = item.note.Name
		}
		return replace(noteName, file)
	})
}

func transferResourceLink(note, attachment string) string {
	if note == "" {
		return ""
	}
	if attachment != "" {
		return importedAttachmentLink(note, attachment)
	}
	return "/notes/" + path.Base(note)
}

func (s *Store) importDisposition(ctx context.Context, db importQuery, item importNote, plan *importPlan, equivalent func(importCandidate, string) bool) (string, importCandidate, error) {
	if len(plan.candidates) == 0 {
		if plan.collision != "" {
			return "id_collision", importCandidate{}, nil
		}
		return "", importCandidate{}, nil
	}
	expected := make([]string, 0, len(plan.files))
	for _, file := range plan.files {
		expected = append(expected, file.SHA256)
	}
	slices.Sort(expected)
	incomingTags := sortedImportTags(item.note.Tags)
	for _, candidate := range plan.candidates {
		if !slices.Equal(candidate.digests, expected) {
			continue
		}
		var content, state, tagsJSON string
		var pinned bool
		if err := db.QueryRowContext(ctx, `SELECT content,state,tags_json,pinned FROM notes WHERE instance_id=? AND user_name=? AND name=?`,
			s.Settings.Memos.InstanceID, s.Settings.Memos.User, candidate.name).Scan(&content, &state, &tagsJSON, &pinned); err != nil {
			return "", importCandidate{}, err
		}
		var tags []string
		if err := json.Unmarshal([]byte(tagsJSON), &tags); err != nil {
			return "", importCandidate{}, err
		}
		if state == item.note.State && pinned == item.note.Pinned &&
			slices.Equal(sortedImportTags(tags), incomingTags) && equivalent(candidate, content) {
			return "identical", candidate, nil
		}
	}
	return "changed", plan.candidates[0], nil
}

func sortedImportTags(tags []string) []string {
	tags = slices.Clone(tags)
	slices.Sort(tags)
	return slices.Compact(tags)
}

func (s *Store) scanImport(ctx context.Context, pkg *importPackage, tx *sql.Tx, keepBoth bool) (importSummary, []string, error) {
	summary := importSummary{Format: pkg.format, Conflicts: []importConflict{}, Warnings: pkg.warnings}
	var db importQuery = s.state
	if tx != nil {
		db = tx
	}
	origins, err := readTransferOrigins(ctx, db, s.Settings.Memos.InstanceID, s.Settings.Web.PublicOrigin)
	if err != nil {
		return summary, nil, err
	}
	plans := map[string]*importPlan{}
	paths := map[string]string{}
	filePaths := map[string]transferFilePath{}
	existingNotes := map[string]string{}
	existingFiles := map[string]transferFilePath{}
	if err := pkg.eachNote(ctx, func(member string, item importNote) error {
		files, err := s.importFiles(ctx, pkg, member, item, false)
		if err != nil {
			return err
		}
		plan := &importPlan{name: item.note.Name, files: files}
		if err := s.findImportTargets(ctx, db, item, plan); err != nil {
			return err
		}
		for _, candidate := range plan.candidates {
			existingNotes[candidate.name] = item.note.Name
			for original, current := range candidate.matched {
				existingFiles[current] = transferFilePath{candidate.name, original}
			}
		}
		plans[item.note.Name] = plan
		if pkg.format != "flomo" {
			paths[member] = item.note.Name
		}
		for _, file := range item.files {
			memberPath := path.Clean(path.Join(path.Dir(member), file.Path))
			entry := transferFilePath{item.note.Name, file.Name}
			filePaths[item.note.Name+"\x00"+memberPath] = entry
			if pkg.format == "moerise-zip" {
				filePaths[memberPath] = entry
			}
		}
		return nil
	}); err != nil {
		return summary, nil, err
	}
	names := []string{}
	remapped := map[string]string{}
	reserved := map[string]bool{}
	err = pkg.eachNote(ctx, func(member string, item importNote) error {
		plan := plans[item.note.Name]
		incoming := rewriteImportedContent(member, item, paths, filePaths, func(note, attachment string) string {
			if plans[note] != nil {
				return transferResourceLink(note, attachment)
			}
			return ""
		})
		conflict, candidate, err := s.importDisposition(ctx, db, item, plan, func(candidate importCandidate, content string) bool {
			saved := rewriteTransferLinks(content, func(raw string, _ bool) string {
				note, attachment := origins.target(raw)
				if attachment != "" {
					entry, ok := existingFiles[attachment]
					if ok && (note == "" || note == entry.note) {
						return transferResourceLink(existingNotes[entry.note], entry.path)
					}
					return ""
				}
				if note == candidate.name {
					return transferResourceLink(item.note.Name, "")
				}
				return transferResourceLink(existingNotes[note], "")
			})
			return saved == incoming
		})
		if err != nil {
			return err
		}
		summary.Notes++
		summary.Attachments += len(item.files)
		if conflict != "" {
			summary.Conflicts = append(summary.Conflicts, importConflict{item.note.Name, conflict})
		}
		plan.skip = conflict == "identical" || conflict == "changed" && !keepBoth
		if plan.skip {
			plan.name, plan.assigned = candidate.name, candidate.matched
			remapped[item.note.Name] = plan.name
			summary.Skipped++
			return nil
		}
		summary.Created++
		if tx == nil {
			return nil
		}
		if conflict != "" {
			plan.name = "memos/" + newID()
		}
		remapped[item.note.Name] = plan.name
		plan.assigned = map[string]string{}
		for _, file := range plan.files {
			name := file.Name
			instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
			for {
				var exists bool
				if err := db.QueryRowContext(ctx, `SELECT EXISTS(
					SELECT 1 FROM note_attachments WHERE instance_id=? AND user_name=? AND name=?
					UNION ALL SELECT 1 FROM note_revisions r,json_each(r.before_attachments_json) f
					WHERE r.instance_id=? AND r.user_name=? AND f.type='object' AND json_extract(f.value,'$.name')=?
				)`, instance, author, name, instance, author, name).Scan(&exists); err != nil {
					return err
				}
				if !exists && !reserved[name] {
					break
				}
				name = "attachments/" + newID()
				pkg.addWarning("attachment_ids_changed")
			}
			plan.assigned[file.Name], reserved[name] = name, true
		}
		return nil
	})
	if err != nil || tx == nil {
		summary.Warnings = pkg.warnings
		return summary, nil, err
	}
	err = pkg.eachNote(ctx, func(member string, item importNote) error {
		plan := plans[item.note.Name]
		if plan.skip {
			return nil
		}
		for index := range item.files {
			item.files[index].SHA256 = plan.files[index].SHA256
		}
		files, err := s.importFiles(ctx, pkg, member, item, true)
		if err != nil {
			return err
		}
		for index := range files {
			files[index].Name = plan.assigned[files[index].Name]
		}
		note := item.note
		note.Name = plan.name
		note.Content = rewriteImportedContent(member, item, paths, filePaths, func(target, attachment string) string {
			mapped := plans[target]
			if mapped == nil || attachment != "" && mapped.assigned[attachment] == "" {
				return ""
			}
			return transferResourceLink(mapped.name, mapped.assigned[attachment])
		})
		remapTransferRelations(note.Relations, remapped)
		note.Creator = s.Settings.Memos.User
		note.Files = files
		note.SourceMeta = sql.NullString{String: string(canonicalJSON(item.source)), Valid: true}
		refreshNativeHash(&note)
		if err := s.writeNativeNote(ctx, tx, &note); err != nil {
			return err
		}
		names = append(names, note.Name)
		return nil
	})
	summary.Warnings = pkg.warnings
	return summary, names, err
}

func (p *importPackage) addWarning(warning string) {
	if !slices.Contains(p.warnings, warning) {
		p.warnings = append(p.warnings, warning)
	}
}

func (s *Store) commitImport(ctx context.Context, pkg *importPackage, keepBoth bool) (importSummary, error) {
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	if err := s.requireReady(ctx); err != nil {
		return importSummary{}, err
	}
	var summary importSummary
	var names []string
	err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		var err error
		summary, names, err = s.scanImport(ctx, pkg, tx, keepBoth)
		if err != nil {
			return err
		}
		return s.checkAttachmentQuota(ctx, tx)
	})
	if err != nil {
		return summary, errors.Join(err, s.collectOrphanAttachments(context.WithoutCancel(ctx)))
	}
	if len(names) == 0 {
		return summary, nil
	}
	s.projectionDirty.Store(true)
	publishCtx := context.WithoutCancel(ctx)
	err = transactionContext(publishCtx, s.index, func(tx *sql.Tx) error {
		for _, name := range names {
			note, err := s.readNativeNote(publishCtx, name)
			if err != nil {
				return err
			}
			if _, err := s.put(tx, note.memo()); err != nil {
				return err
			}
		}
		if _, err := tx.ExecContext(publishCtx, `UPDATE projection_meta SET sync_generation=? WHERE instance_id=?`,
			newID(), s.Settings.Memos.InstanceID); err != nil {
			return err
		}
		return s.advanceProjection(tx)
	})
	if err == nil {
		s.projectionDirty.Store(false)
		s.wakeBackground()
	}
	return summary, err
}

func previewError(err error) error {
	return failure("IMPORT_INVALID", err.Error(), 422, false)
}

func streamDeadlines(w http.ResponseWriter) {
	controller := http.NewResponseController(w)
	_ = controller.SetReadDeadline(time.Time{})
	_ = controller.SetWriteDeadline(time.Time{})
}

func (a *ClientAPI) previewImport(w http.ResponseWriter, r *http.Request, identity *SessionIdentity) (any, int, error) {
	store := a.app.Store
	kind := r.URL.Query().Get("format")
	if !slices.Contains([]string{"", "auto", "moerise-zip", "memos-zip", "flomo", "markdown-zip"}, kind) {
		return nil, 0, previewError(errors.New("unsupported import format"))
	}
	streamDeadlines(w)
	dir, err := os.MkdirTemp(store.transferDirectory(), "import-")
	if err != nil {
		return nil, 0, err
	}
	keep := false
	defer func() {
		if !keep {
			_ = os.RemoveAll(dir)
		}
	}()
	filename := filepath.Join(dir, "package")
	file, err := os.OpenFile(filename, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return nil, 0, err
	}
	r.Body = http.MaxBytesReader(w, r.Body, store.Settings.MaxImportBytes)
	_, err = io.Copy(file, r.Body)
	if err := errors.Join(err, file.Close()); err != nil {
		var limit *http.MaxBytesError
		if errors.As(err, &limit) {
			return nil, 0, failure("IMPORT_TOO_LARGE", "Import exceeds the configured size limit", 413, false)
		}
		return nil, 0, err
	}
	pkg, closePackage, err := openImportPackage(filename, kind, store.Settings.MaxImportBytes)
	if err != nil {
		return nil, 0, previewError(err)
	}
	defer closePackage()
	summary, _, err := store.scanImport(r.Context(), pkg, nil, false)
	if err != nil {
		return nil, 0, previewError(err)
	}
	record, _ := json.Marshal(previewRecord{identity.sessionHash, pkg.format, time.Now().Add(importPreviewLifetime)})
	if err := os.WriteFile(filepath.Join(dir, "preview.json"), record, 0600); err != nil {
		return nil, 0, err
	}
	keep = true
	summary.PreviewID = filepath.Base(dir)
	return summary, 200, nil
}

func (a *ClientAPI) finishImport(w http.ResponseWriter, r *http.Request, identity *SessionIdentity) (any, int, error) {
	var body finishImportRequest
	if err := readClientJSON(w, r, 4096, []string{"preview_id", "keep_both"}, &body); err != nil {
		return nil, 0, err
	}
	missing := failure("NOT_FOUND", "Import preview is unavailable", 404, false)
	if !strings.HasPrefix(body.ID, "import-") || !idempotencyPattern.MatchString(body.ID) {
		return nil, 0, missing
	}
	store := a.app.Store
	dir := filepath.Join(store.transferDirectory(), body.ID)
	preview, err := readImportPreview(dir)
	if err != nil || preview.Session != identity.sessionHash || !time.Now().Before(preview.Expires) {
		return nil, 0, missing
	}
	processing := dir + "-processing"
	if err := os.Rename(dir, processing); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, 0, missing
		}
		return nil, 0, err
	}
	defer os.RemoveAll(processing)
	if r.URL.Path == "/api/app/v1/import/cancel" {
		return nil, 204, nil
	}
	streamDeadlines(w)
	pkg, closePackage, err := openImportPackage(filepath.Join(processing, "package"), preview.Format, store.Settings.MaxImportBytes)
	if err != nil {
		return nil, 0, previewError(err)
	}
	defer closePackage()
	result, err := store.commitImport(r.Context(), pkg, body.KeepBoth)
	return result, 200, err
}
