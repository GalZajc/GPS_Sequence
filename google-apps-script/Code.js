/**
 * Google Apps Script Web App za prejemanje GPS točk iz Android aplikacije "GPS Sequence".
 * 
 * Ta skripta sprejme paket (batch) točk v JSON obliki preko HTTP POST zahteve
 * in jih dopiše v datoteko na vašem Google Drive (gps_tracks/gps_track_YYYY-MM-DD.jsonl).
 *
 * Ročni popravki poti (barve, neraziskana križišča ...) so ločeni v mapi gps_sequence_popravki in meritev
 * nikoli ne spreminjajo: telefon piše v telefon.jsonl, računalnik v racunalnik.jsonl, telefonu pa skripta
 * vrne vrstice z računalnika, ki jih še nima.
 */

var EDITS_FOLDER = "gps_sequence_popravki";

function getFolder(name) {
  var folders = DriveApp.getFoldersByName(name);
  return folders.hasNext() ? folders.next() : DriveApp.createFolder(name);
}

function readLines(folder, name) {
  var files = folder.getFilesByName(name);
  if (!files.hasNext()) return [];
  return files.next().getBlob().getDataAsString("UTF-8").split("\n").filter(function (line) { return line.trim() !== ""; });
}

/** Shrani popravke s telefona (vsakega le enkrat) in vrne nove z računalnika. */
function exchangeEdits(edits, desktopFrom) {
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    var folder = getFolder(EDITS_FOLDER);
    if (edits.length > 0) {
      var lines = readLines(folder, "telefon.jsonl");
      var known = {};
      lines.forEach(function (line) { known[line] = true; });
      var added = edits.filter(function (line) { return typeof line === "string" && !known[line]; });
      if (added.length > 0) {
        var content = lines.concat(added).join("\n") + "\n";
        var files = folder.getFilesByName("telefon.jsonl");
        if (files.hasNext()) files.next().setContent(content);
        else folder.createFile("telefon.jsonl", content, MimeType.PLAIN_TEXT);
      }
    }
    var desktop = readLines(folder, "racunalnik.jsonl");
    var from = desktopFrom <= desktop.length ? desktopFrom : 0;
    return { edits_saved: edits.length, desktop_from: from, desktop_edits: desktop.slice(from) };
  } finally {
    lock.releaseLock();
  }
}

function answer(content) {
  return ContentService.createTextOutput(JSON.stringify(content)).setMimeType(ContentService.MimeType.JSON);
}

function doPost(e) {
  try {
    if (!e || !e.postData || !e.postData.contents) {
      return ContentService.createTextOutput(JSON.stringify({
        status: "error",
        message: "Prazen zahtevek"
      })).setMimeType(ContentService.MimeType.JSON);
    }

    var payload = JSON.parse(e.postData.contents);
    var points = payload.points || [];
    // Popravki so na vrsti prvi: če pri njih pride do napake, telefon ponovi vse, meritve pa se ne podvojijo.
    var exchanged = Array.isArray(payload.edits) ? exchangeEdits(payload.edits, Number(payload.desktop_from) || 0) : {};

    if (!Array.isArray(points) || points.length === 0) {
      return answer(Object.assign({ status: "ok", count: 0, message: "Ni novih točk" }, exchanged));
    }

    // Poišči ali ustvari mapo 'gps_tracks' na Google Drive
    var folderName = "gps_tracks";
    var folders = DriveApp.getFoldersByName(folderName);
    var folder;
    if (folders.hasNext()) {
      folder = folders.next();
    } else {
      folder = DriveApp.createFolder(folderName);
    }

    // Določi ime datoteke glede na današnji datum (UTC)
    var now = new Date();
    var dateStr = Utilities.formatDate(now, "UTC", "yyyy-MM-dd");
    var fileName = "gps_track_" + dateStr + ".jsonl";

    // Pripravi vrstice za zapis (vsaka točka v svoji vrstici kot JSON)
    var linesToAdd = "";
    for (var i = 0; i < points.length; i++) {
      linesToAdd += JSON.stringify(points[i]) + "\n";
    }

    // Poišči obstoječo datoteko ali ustvari novo
    var files = folder.getFilesByName(fileName);
    if (files.hasNext()) {
      var file = files.next();
      var existingContent = file.getBlob().getDataAsString();
      file.setContent(existingContent + linesToAdd);
    } else {
      folder.createFile(fileName, linesToAdd, MimeType.PLAIN_TEXT);
    }

    return answer(Object.assign({ status: "ok", count: points.length, saved_at: now.toISOString() }, exchanged));

  } catch (error) {
    return ContentService.createTextOutput(JSON.stringify({
      status: "error",
      message: error.toString()
    })).setMimeType(ContentService.MimeType.JSON);
  }
}

function doGet(e) {
  return ContentService.createTextOutput(JSON.stringify({
    status: "ok",
    message: "GPS Sequence Webhook je aktiven in pripravljen za sprejem podatkov."
  })).setMimeType(ContentService.MimeType.JSON);
}
