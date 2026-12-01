//! The root provider table, read from the data file `root_providers.txt`.

use super::{MAX_DOMAIN_LEN, is_name};

/// Longest provider name, in bytes.
pub const MAX_PROVIDER_NAME_LEN: usize = 32;
/// Most domains on one line.
pub const MAX_DOMAINS_PER_PROVIDER: usize = 8;
/// Most providers in the table.
pub const MAX_PROVIDERS: usize = 32;

/// The data file compiled into the bridge.
const BUILTIN: &str = include_str!("root_providers.txt");

/// One root provider and its stock domains.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProviderRow {
    /// The provider name, for example `kernelsu`.
    pub name: &'static str,
    /// The stock domains, for example `ksu`.
    pub domains: Vec<&'static str>,
}

/// The table of root providers.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProviderTable {
    rows: Vec<ProviderRow>,
    problems: Vec<String>,
}

impl ProviderTable {
    /// The table from the compiled-in data file.
    pub fn builtin() -> Self {
        Self::parse(BUILTIN)
    }

    /// Parses table text. A bad line is skipped and listed in [`Self::problems`]; lines after
    /// [`MAX_PROVIDERS`] rows are skipped too.
    pub fn parse(text: &'static str) -> Self {
        let mut rows: Vec<ProviderRow> = Vec::new();
        let mut problems = Vec::new();
        for (index, raw) in text.lines().enumerate() {
            let line = raw.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let number = index.saturating_add(1);
            if rows.len() >= MAX_PROVIDERS {
                problems.push(format!(
                    "line {number}: more than {MAX_PROVIDERS} providers"
                ));
                continue;
            }
            match parse_row(line) {
                Ok(row) if rows.iter().any(|r| r.name == row.name) => {
                    problems.push(format!(
                        "line {number}: provider {} is listed twice",
                        row.name
                    ));
                }
                Ok(row) => rows.push(row),
                Err(reason) => problems.push(format!("line {number}: {reason}")),
            }
        }
        Self { rows, problems }
    }

    /// The rows, in file order.
    pub fn rows(&self) -> &[ProviderRow] {
        &self.rows
    }

    /// The lines that were skipped, with the reason.
    pub fn problems(&self) -> &[String] {
        &self.problems
    }

    /// The providers whose stock domains include `domain`, in table order.
    pub fn providers_of(&self, domain: &str) -> Vec<&'static str> {
        self.rows
            .iter()
            .filter(|row| row.domains.contains(&domain))
            .map(|row| row.name)
            .collect()
    }
}

fn parse_row(line: &'static str) -> Result<ProviderRow, &'static str> {
    let mut fields = line.split('|');
    let (Some(name), Some(domains), None) = (fields.next(), fields.next(), fields.next()) else {
        return Err("a line needs exactly two fields: name|domains");
    };
    let name = name.trim();
    if !is_name(name, MAX_PROVIDER_NAME_LEN) {
        return Err("bad provider name");
    }
    let mut list: Vec<&'static str> = Vec::new();
    for domain in domains.split(',') {
        let domain = domain.trim();
        if !is_name(domain, MAX_DOMAIN_LEN) {
            return Err("bad domain name");
        }
        if list.len() >= MAX_DOMAINS_PER_PROVIDER {
            return Err("too many domains");
        }
        if !list.contains(&domain) {
            list.push(domain);
        }
    }
    Ok(ProviderRow {
        name,
        domains: list,
    })
}
