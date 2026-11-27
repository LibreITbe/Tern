//! "Search everything" for the command palette: events, tasks and files from
//! the cache (offline too). Mail and people are searched by their own commands.

use serde::Serialize;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::calendar::OccurrenceRow;
use crate::error::CommandError;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TaskHit {
    pub account: String,
    pub id: String,
    pub title: String,
    pub due: Option<String>,
    pub done: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FileHit {
    pub account: String,
    pub id: String,
    pub name: String,
    pub parent_id: Option<String>,
    pub is_folder: bool,
    /// The folder it is in ("" at the top).
    pub folder: String,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Everything {
    pub events: Vec<OccurrenceRow>,
    pub tasks: Vec<TaskHit>,
    pub files: Vec<FileHit>,
}

/// Lower case without accents, for matching ("Café" ~ "cafe").
fn fold(s: &str) -> String {
    s.to_lowercase()
        .chars()
        .map(|c| match c {
            'à' | 'á' | 'â' | 'ä' | 'ã' | 'å' => 'a',
            'è' | 'é' | 'ê' | 'ë' => 'e',
            'ì' | 'í' | 'î' | 'ï' => 'i',
            'ò' | 'ó' | 'ô' | 'ö' | 'õ' => 'o',
            'ù' | 'ú' | 'û' | 'ü' => 'u',
            'ç' => 'c',
            'ñ' => 'n',
            c => c,
        })
        .collect()
}

fn matches(words: &[String], text: &str) -> bool {
    let t = fold(text);
    words.iter().all(|w| t.contains(w.as_str()))
}

pub async fn search(
    svc: &AccountService,
    query: String,
    limit: usize,
) -> Result<Everything, CommandError> {
    let words: Vec<String> = fold(&query).split_whitespace().map(str::to_owned).collect();
    let mut out = Everything::default();
    if words.is_empty() || words.iter().map(String::len).sum::<usize>() < 2 {
        return Ok(out);
    }
    let limit = limit.clamp(1, 20);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64);
    for info in svc.account_infos().await? {
        let k = info.account.key.as_str().to_owned();
        let own = crate::calendar::own_addresses(svc, &k)
            .await
            .unwrap_or_default();
        let (k2, w) = (k.clone(), words.clone());
        let (events, tasks, files) = with_db(svc.db(), move |s| {
            let mut events = Vec::new();
            let mut tasks = Vec::new();
            for e in s.events(&k2)? {
                let text = format!(
                    "{} {} {}",
                    e["title"].as_str().unwrap_or_default(),
                    e["description"].as_str().unwrap_or_default(),
                    e["locations"]
                        .as_object()
                        .map(|m| m
                            .values()
                            .filter_map(|l| l["name"].as_str())
                            .collect::<Vec<_>>()
                            .join(" "))
                        .unwrap_or_default()
                );
                if !matches(&w, &text) {
                    continue;
                }
                if tern_calendar::is_task(&e) {
                    tasks.push(e);
                } else {
                    events.push(e);
                }
            }
            let nodes = s.file_nodes(&k2)?;
            Ok((events, tasks, nodes))
        })
        .await?;
        // Events: the next time it happens, else the last time.
        for e in &events {
            let view = tern_calendar::event_from_json(e);
            let upcoming = tern_calendar::occurrences(e, now - 86_400, now + 2 * 366 * 86_400)
                .into_iter()
                .find(|o| o.end_utc > now);
            let occurrence = upcoming.or_else(|| {
                tern_calendar::occurrences(e, now - 3 * 366 * 86_400, now)
                    .into_iter()
                    .last()
            });
            if let Some(occurrence) = occurrence {
                out.events.push(OccurrenceRow {
                    account: k.clone(),
                    calendar_id: view.calendar_ids.first().cloned().unwrap_or_default(),
                    occurrence,
                    my_status: crate::calendar::my_status(&view, &own),
                });
            }
        }
        for e in &tasks {
            let task = tern_calendar::task_from_json(e);
            out.tasks.push(TaskHit {
                account: k.clone(),
                id: task.id,
                title: task.title,
                due: task.due,
                done: task.done,
            });
        }
        // Files, not Tern's own `.tern` folder.
        let hidden: Vec<&str> = files
            .iter()
            .filter(|n| {
                n.is_folder && n.parent_id.is_none() && n.name == tern_core::SETTINGS_FOLDER
            })
            .map(|n| n.id.as_str())
            .collect();
        for n in &files {
            if hidden.contains(&n.id.as_str())
                || n.parent_id.as_deref().is_some_and(|p| hidden.contains(&p))
                || !matches(&words, &n.name)
            {
                continue;
            }
            let folder = n
                .parent_id
                .as_deref()
                .and_then(|p| files.iter().find(|x| x.id == p))
                .map(|x| x.name.clone())
                .unwrap_or_default();
            out.files.push(FileHit {
                account: k.clone(),
                id: n.id.clone(),
                name: n.name.clone(),
                parent_id: n.parent_id.clone(),
                is_folder: n.is_folder,
                folder,
            });
        }
    }
    // Coming up first, then the most recent past ones.
    out.events.sort_by_key(|r| {
        let s = r.occurrence.start_utc;
        if r.occurrence.end_utc > now {
            (0, s)
        } else {
            (1, -s)
        }
    });
    out.events.truncate(limit);
    out.tasks
        .sort_by_key(|t| (t.done, t.due.clone().unwrap_or_else(|| "9999".into())));
    out.tasks.truncate(limit);
    out.files
        .sort_by_key(|f| (f.is_folder, f.name.to_lowercase()));
    out.files.truncate(limit);
    Ok(out)
}
