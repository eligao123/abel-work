//! Two-tier argv safety policy and credential masking for host RPCs.

pub(super) const MAX_ARGV_DENY_SAMPLE_BYTES: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ArgvDecision {
    Allow,
    ForceGated(String),
    HardDeny(String),
}

pub fn classify_argv(argv: &[String]) -> ArgvDecision {
    if argv.is_empty() {
        return ArgvDecision::Allow;
    }
    let unwrapped = unwrap_wrapper_prefix(argv);
    if let Some(reason) = hard_deny_decision(&unwrapped, argv) {
        return ArgvDecision::HardDeny(reason);
    }
    if let Some(reason) = force_gated_decision(&unwrapped, argv) {
        return ArgvDecision::ForceGated(reason);
    }
    ArgvDecision::Allow
}

pub(super) fn normalize_program_name(raw: &str) -> String {
    let trimmed = raw.trim().trim_matches(|ch| ch == '"' || ch == '\'');
    let base = trimmed
        .rsplit(|ch: char| ch == '/' || ch == '\\')
        .next()
        .unwrap_or(trimmed);
    let lower = base.to_ascii_lowercase();
    lower.strip_suffix(".exe").unwrap_or(&lower).to_string()
}

pub(super) fn is_elevation_program(program: &str) -> bool {
    matches!(program, "sudo" | "su" | "doas" | "pkexec" | "runas")
}

pub(super) fn is_shell_program(program: &str) -> bool {
    matches!(
        program,
        "sh" | "bash" | "zsh" | "dash" | "fish" | "pwsh" | "powershell" | "cmd"
    )
}

pub(super) fn is_python_program(program: &str) -> bool {
    if program == "python" {
        return true;
    }
    match program.strip_prefix("python") {
        Some(rest) => {
            !rest.is_empty()
                && rest
                    .chars()
                    .all(|ch| ch.is_ascii_digit() || ch == '.')
        }
        None => false,
    }
}

pub(super) fn short_flag_cluster_contains(arg: &str, needle: char) -> bool {
    arg.starts_with('-')
        && !arg.starts_with("--")
        && arg.len() > 1
        && arg[1..].chars().all(|ch| ch.is_ascii_alphabetic())
        && arg[1..].chars().any(|ch| ch == needle)
}

pub(super) fn unwrap_wrapper_prefix(argv: &[String]) -> Vec<String> {
    let mut current = argv.to_vec();
    for _ in 0..4 {
        if current.is_empty() {
            return current;
        }
        let program = normalize_program_name(&current[0]);
        let rest = &current[1..];
        if program == "env" {
            if let Some(expanded) = expand_env_split_string(rest) {
                current = expanded;
                continue;
            }
        }
        let next = match program.as_str() {
            "env" => skip_env_prefix(rest),
            "command" => skip_command_prefix(rest),
            "xargs" => skip_xargs_prefix(rest),
            "nohup" => skip_simple_options(rest),
            "timeout" => skip_timeout_prefix(rest),
            "nice" => skip_nice_prefix(rest),
            "time" => skip_time_prefix(rest),
            "exec" => skip_exec_prefix(rest),
            "stdbuf" => skip_stdbuf_prefix(rest),
            "setsid" => skip_simple_options(rest),
            _ => return current,
        };
        if next >= rest.len() {
            return current;
        }
        current = rest[next..].to_vec();
    }
    current
}

pub(super) fn expand_env_split_string(rest: &[String]) -> Option<Vec<String>> {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        let command_text = if arg == "-S" || arg == "--split-string" {
            rest.get(index + 1).map(String::as_str)?
        } else if let Some(value) = arg.strip_prefix("--split-string=") {
            value
        } else if arg == "--" {
            return None;
        } else if arg.starts_with('-') || arg.contains('=') {
            index += 1;
            continue;
        } else {
            return None;
        };
        let mut expanded: Vec<String> = command_text
            .split_whitespace()
            .map(str::to_string)
            .collect();
        if expanded.is_empty() {
            return None;
        }
        expanded.extend(rest[index + 1..].iter().cloned());
        return Some(expanded);
    }
    None
}

pub(super) fn skip_env_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if matches!(arg, "-u" | "--unset" | "-C" | "--chdir") {
            index += 2;
            continue;
        }
        if arg.starts_with("--unset=") || arg.starts_with("--chdir=") {
            index += 1;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        if arg.contains('=') && !arg.starts_with('=') {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_command_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_xargs_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if matches!(
            arg,
            "-I" | "-n" | "-P" | "-L" | "-s" | "-d" | "-E" | "-a" | "--max-args"
                | "--max-procs"
                | "--max-lines"
                | "--max-chars"
                | "--delimiter"
                | "--eof"
                | "--arg-file"
                | "--replace"
                | "--process-slot-var"
        ) {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_simple_options(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_timeout_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            index += 1;
            break;
        }
        if matches!(arg, "-s" | "--signal" | "-k" | "--kill-after") {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        index += 1;
        break;
    }
    index
}

pub(super) fn skip_nice_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg == "-n" || arg == "--adjustment" {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_time_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if matches!(arg, "-f" | "--format" | "-o" | "--output") {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_exec_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg == "-a" {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn skip_stdbuf_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

pub(super) fn token_references_protected_credential(raw: &str) -> bool {
    let lower = raw.to_ascii_lowercase();
    if lower.contains("identity.key")
        || lower.contains("registry.lock.json")
        || lower.contains("authorized_keys")
        || lower.contains("id_rsa")
        || lower.contains("id_ed25519")
        || lower.contains(".ssh")
    {
        return true;
    }
    if lower
        .split(|ch| ch == '/' || ch == '\\')
        .any(|segment| segment == ".abel")
    {
        return true;
    }
    lower.contains(".config/abel-hostd")
        || lower.contains("~/abel-hostd")
        || lower.starts_with("abel-hostd/")
        || lower.contains("/abel-hostd/")
        || lower.contains("\\abel-hostd\\")
}

pub(super) fn normalize_target_token(raw: &str) -> String {
    let mut value = raw
        .trim()
        .trim_matches(|ch| ch == '"' || ch == '\'' || ch == '`')
        .trim();
    if let Some(rest) = value.strip_prefix(">>") {
        value = rest.trim();
    } else if let Some(rest) = value.strip_prefix('>') {
        value = rest.trim();
    }
    let mut out = value.to_string();
    while out.len() > 1 && out.ends_with('/') {
        out.pop();
    }
    out
}

pub(super) fn is_root_or_system_target(raw: &str) -> bool {
    let token = normalize_target_token(raw);
    if token == "/" || token.starts_with("/*") {
        return true;
    }
    let lower = token.to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "~" | "$home" | "${home}" | "~/*" | "$home/*" | "${home}/*"
    ) {
        return true;
    }
    for sensitive in ["/etc", "/boot", "/usr", "/var", "/sys", "/proc", "/dev"] {
        if token == sensitive || token.starts_with(&format!("{sensitive}/")) {
            return true;
        }
    }
    false
}

pub(super) fn is_sensitive_write_path(raw: &str) -> bool {
    let token = normalize_target_token(raw);
    for sensitive in ["/etc", "/boot", "/sys", "/proc"] {
        if token == sensitive || token.starts_with(&format!("{sensitive}/")) {
            return true;
        }
    }
    if token == "/dev" {
        return true;
    }
    if let Some(rest) = token.strip_prefix("/dev/") {
        return !matches!(
            rest,
            "null" | "zero" | "stdout" | "stderr" | "tty" | "random" | "urandom"
        ) && !rest.starts_with("fd/");
    }
    false
}

pub(super) fn is_sensitive_write_target(raw: &str) -> bool {
    is_sensitive_write_path(raw) || token_references_protected_credential(raw)
}

pub(super) fn command_operands(args: &[String]) -> Vec<&str> {
    let mut operands = Vec::new();
    let mut options_ended = false;
    for arg in args {
        if options_ended {
            operands.push(arg.as_str());
            continue;
        }
        if arg == "--" {
            options_ended = true;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            continue;
        }
        operands.push(arg.as_str());
    }
    operands
}

pub(super) fn rm_has_recursive_force(args: &[String]) -> bool {
    let mut recursive = false;
    let mut force = false;
    for arg in args {
        if arg == "--" {
            break;
        }
        if arg.starts_with("--") {
            match arg.as_str() {
                "--recursive" => recursive = true,
                "--force" => force = true,
                _ => {}
            }
        } else if arg.starts_with('-') && arg.len() > 1 {
            for ch in arg[1..].chars() {
                match ch {
                    'r' | 'R' => recursive = true,
                    'f' => force = true,
                    _ => {}
                }
            }
        }
    }
    recursive && force
}

pub(super) fn chmod_is_world_writable(args: &[String]) -> bool {
    let operands = command_operands(args);
    let Some(mode) = operands.first() else {
        return false;
    };
    let lower = mode.to_ascii_lowercase();
    let trimmed = lower.trim_start_matches('0');
    trimmed == "777" || lower.contains("a+rwx") || lower.contains("a=rwx")
}

pub(super) fn sed_in_place(args: &[String]) -> bool {
    args.iter().any(|arg| {
        let lower = arg.as_str();
        lower == "-i"
            || lower.starts_with("-i")
            || lower.starts_with("--in-place")
            || short_flag_cluster_contains(lower, 'i')
    })
}

pub(super) fn target_directory_option(args: &[String]) -> Option<String> {
    let mut index = 0usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if arg == "--" {
            break;
        }
        if arg == "-t" || arg == "--target-directory" {
            return args.get(index + 1).cloned();
        }
        if let Some(value) = arg.strip_prefix("--target-directory=") {
            return Some(value.to_string());
        }
        if arg.starts_with("-t") && arg.len() > 2 && !arg.starts_with("--") {
            return Some(arg[2..].to_string());
        }
        index += 1;
    }
    None
}

pub(super) fn direct_write_sensitive_target(program: &str, args: &[String]) -> Option<String> {
    let operands = command_operands(args);
    let candidate: Option<String> = match program {
        "tee" | "touch" | "truncate" | "unlink" | "shred" | "mkdir" | "rmdir" => operands
            .iter()
            .copied()
            .find(|target| is_sensitive_write_target(target))
            .map(str::to_string),
        "cp" | "mv" | "install" | "ln" => {
            if let Some(dir) = target_directory_option(args) {
                if is_sensitive_write_target(&dir) {
                    Some(dir)
                } else {
                    None
                }
            } else {
                operands
                    .last()
                    .copied()
                    .filter(|target| is_sensitive_write_target(target))
                    .map(str::to_string)
            }
        }
        "sed" if sed_in_place(args) => operands
            .iter()
            .skip(1)
            .copied()
            .find(|target| is_sensitive_write_target(target))
            .map(str::to_string),
        _ => None,
    };
    candidate.map(|_| "sensitive write target".to_string())
}

pub(super) fn token_is_redirection_operator(token: &str) -> bool {
    let trimmed = token.trim();
    if !trimmed.ends_with('>') {
        return false;
    }
    trimmed
        .chars()
        .all(|ch| ch == '>' || ch.is_ascii_digit() || ch.is_whitespace())
}

pub(super) fn token_has_sensitive_redirection_target(token: &str) -> bool {
    let mut chars = token.chars().peekable();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    while let Some(ch) = chars.next() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        if ch == '\'' || ch == '"' {
            quote = Some(ch);
            continue;
        }
        if ch != '>' {
            continue;
        }
        while matches!(chars.peek(), Some('>')) {
            chars.next();
        }
        while matches!(chars.peek(), Some(next) if next.is_whitespace()) {
            chars.next();
        }
        if matches!(chars.peek(), Some('&')) {
            continue;
        }
        let mut target = String::new();
        match chars.peek().copied() {
            Some(active @ ('\'' | '"')) => {
                chars.next();
                for next in chars.by_ref() {
                    if next == active {
                        break;
                    }
                    target.push(next);
                }
            }
            _ => {
                while let Some(next) = chars.peek().copied() {
                    if next.is_whitespace()
                        || matches!(next, ';' | '|' | '&' | ')' | '(' | '<' | '>')
                    {
                        break;
                    }
                    target.push(next);
                    chars.next();
                }
            }
        }
        let target = target.trim_matches(|ch| ch == '\'' || ch == '"' || ch == '`');
        if !target.is_empty() && is_sensitive_write_target(target) {
            return true;
        }
    }
    false
}

pub(super) fn redirection_sensitive_in_tokens(tokens: &[String]) -> bool {
    for (index, token) in tokens.iter().enumerate() {
        if token_has_sensitive_redirection_target(token) {
            return true;
        }
        if token_is_redirection_operator(token) {
            if let Some(next) = tokens.get(index + 1) {
                if is_sensitive_write_target(next) {
                    return true;
                }
            }
        }
    }
    false
}

pub(super) fn shell_script_flag(program: &str, arg: &str) -> bool {
    let lower = arg.to_ascii_lowercase();
    match program {
        "cmd" => lower == "/c" || lower == "/k",
        "powershell" | "pwsh" => {
            lower == "-command"
                || lower == "-c"
                || lower.starts_with("-command")
                || lower.starts_with("-encodedcommand")
                || lower == "-ec"
                || lower == "-e"
        }
        _ => {
            lower == "-c"
                || lower == "-lc"
                || lower == "--command"
                || short_flag_cluster_contains(arg, 'c')
        }
    }
}

pub(super) fn python_script_flag(arg: &str) -> bool {
    arg.eq_ignore_ascii_case("-c") || short_flag_cluster_contains(arg, 'c')
}

pub(super) fn node_script_flag(arg: &str) -> bool {
    matches!(arg, "-e" | "--eval" | "-p" | "--print")
}

pub(super) fn perl_script_flag(arg: &str) -> bool {
    arg == "-e"
        || arg == "-E"
        || short_flag_cluster_contains(arg, 'e')
        || short_flag_cluster_contains(arg, 'E')
}

pub(super) fn ruby_script_flag(arg: &str) -> bool {
    arg == "-e" || short_flag_cluster_contains(arg, 'e')
}

pub(super) fn php_script_flag(arg: &str) -> bool {
    arg == "-r" || short_flag_cluster_contains(arg, 'r')
}

pub(super) fn is_awk_system_arg(arg: &str) -> bool {
    let lower = arg.to_ascii_lowercase();
    lower.contains("system(") || lower.contains("system (")
}

pub(super) fn collect_scripts_after_flag<F: Fn(&str) -> bool>(
    args: &[String],
    is_flag: F,
) -> Vec<String> {
    let mut scripts = Vec::new();
    let mut index = 0usize;
    while index < args.len() {
        if is_flag(&args[index]) {
            if let Some(script) = args.get(index + 1) {
                scripts.push(script.clone());
            }
            index += 2;
        } else {
            index += 1;
        }
    }
    scripts
}

pub(super) fn inline_scripts_for(argv: &[String]) -> Vec<String> {
    let Some(first) = argv.first() else {
        return Vec::new();
    };
    let program = normalize_program_name(first);
    let args = &argv[1..];
    if is_shell_program(&program) {
        return collect_scripts_after_flag(args, |arg| shell_script_flag(&program, arg));
    }
    if is_python_program(&program) {
        return collect_scripts_after_flag(args, python_script_flag);
    }
    match program.as_str() {
        "node" => collect_scripts_after_flag(args, node_script_flag),
        "perl" => collect_scripts_after_flag(args, perl_script_flag),
        "ruby" => collect_scripts_after_flag(args, ruby_script_flag),
        "php" => collect_scripts_after_flag(args, php_script_flag),
        "awk" | "gawk" | "mawk" => args
            .iter()
            .filter(|arg| is_awk_system_arg(arg))
            .cloned()
            .collect(),
        _ => Vec::new(),
    }
}

pub(super) fn contains_command_word(haystack: &str, word: &str) -> bool {
    let bytes = haystack.as_bytes();
    let mut index = 0usize;
    while index < haystack.len() {
        let Some(offset) = haystack[index..].find(word) else {
            return false;
        };
        let start = index + offset;
        let end = start + word.len();
        let before_ok = start == 0 || !is_command_word_byte(bytes[start - 1]);
        let after_ok = end >= bytes.len() || !is_command_word_byte(bytes[end]);
        if before_ok && after_ok {
            return true;
        }
        index = end;
    }
    false
}

pub(super) fn is_command_word_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-'
}

pub(super) fn script_references_protected_credential(lower: &str) -> bool {
    lower.contains("identity.key")
        || lower.contains("registry.lock.json")
        || lower.contains("authorized_keys")
        || lower.contains("id_rsa")
        || lower.contains("id_ed25519")
        || lower.contains(".ssh")
        || lower.split(|ch| ch == '/' || ch == '\\').any(|segment| segment == ".abel")
        || lower.contains(".config/abel-hostd")
        || lower.contains("~/abel-hostd")
        || lower.starts_with("abel-hostd/")
        || lower.contains("/abel-hostd/")
}

pub(super) fn split_shell_segments(script: &str) -> Vec<&str> {
    let mut segments = Vec::new();
    let mut start = 0usize;
    let mut quote: Option<char> = None;
    let mut escaped = false;
    let mut chars = script.char_indices().peekable();
    while let Some((index, ch)) = chars.next() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        if ch == '\'' || ch == '"' {
            quote = Some(ch);
            continue;
        }
        let separator_len = if ch == ';' || ch == '\n' || ch == '\r' || ch == '|' {
            if ch == '|' && matches!(chars.peek(), Some((_, '|'))) {
                chars.next();
                2
            } else {
                1
            }
        } else if ch == '&' && matches!(chars.peek(), Some((_, '&'))) {
            chars.next();
            2
        } else {
            0
        };
        if separator_len > 0 {
            segments.push(&script[start..index]);
            start = index + separator_len;
        }
    }
    segments.push(&script[start..]);
    segments
        .into_iter()
        .filter(|segment| !segment.trim().is_empty())
        .collect()
}

pub(super) fn tokenize_shell_segment(segment: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    for ch in segment.chars() {
        if escaped {
            current.push(ch);
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            } else {
                current.push(ch);
            }
            continue;
        }
        if ch == '\'' || ch == '"' {
            quote = Some(ch);
            continue;
        }
        if ch.is_whitespace() {
            if !current.is_empty() {
                tokens.push(std::mem::take(&mut current));
            }
            continue;
        }
        current.push(ch);
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

pub(super) fn scan_inline_script_hard_deny(script: &str) -> Option<String> {
    let lower = script.to_ascii_lowercase();
    for word in ["sudo", "su", "doas", "pkexec", "runas"] {
        if contains_command_word(&lower, word) {
            return Some(format!("inline elevation tool {word}"));
        }
    }
    if script_references_protected_credential(&lower) {
        return Some("inline protected credential path".to_string());
    }
    if token_has_sensitive_redirection_target(script) {
        return Some("inline sensitive redirection".to_string());
    }
    for segment in split_shell_segments(script) {
        let tokens = tokenize_shell_segment(segment);
        if tokens.is_empty() {
            continue;
        }
        let unwrapped = unwrap_wrapper_prefix(&tokens);
        if unwrapped.is_empty() {
            continue;
        }
        let program = normalize_program_name(&unwrapped[0]);
        let args = &unwrapped[1..];
        if is_elevation_program(&program) {
            return Some(format!("inline elevation tool {program}"));
        }
        if matches!(program.as_str(), "shutdown" | "reboot" | "poweroff" | "halt")
            || program.starts_with("mkfs")
        {
            return Some(format!("inline system control tool {program}"));
        }
        if program == "dd"
            && args
                .iter()
                .any(|arg| arg.to_ascii_lowercase().starts_with("of=/dev/"))
        {
            return Some("inline dd device write".to_string());
        }
        if program == "rm"
            && rm_has_recursive_force(args)
            && command_operands(args)
                .iter()
                .any(|target| is_root_or_system_target(target))
        {
            return Some("inline destructive recursive rm".to_string());
        }
        if program == "chmod"
            && chmod_is_world_writable(args)
            && command_operands(args)
                .iter()
                .skip(1)
                .any(|target| is_root_or_system_target(target))
        {
            return Some("inline world-writable chmod on sensitive path".to_string());
        }
        if let Some(reason) = direct_write_sensitive_target(&program, args) {
            return Some(format!("inline {reason}"));
        }
    }
    None
}

pub(super) fn hard_deny_decision(unwrapped: &[String], original: &[String]) -> Option<String> {
    for token in original.iter().skip(1).chain(unwrapped.iter().skip(1)) {
        if token_references_protected_credential(token) {
            return Some("protected credential path".to_string());
        }
    }
    if redirection_sensitive_in_tokens(&original[1..])
        || redirection_sensitive_in_tokens(&unwrapped[1..])
    {
        return Some("sensitive redirection target".to_string());
    }
    let Some(first) = unwrapped.first() else {
        return None;
    };
    let program = normalize_program_name(first);
    let args = &unwrapped[1..];
    if is_elevation_program(&program) {
        return Some(format!("elevation tool {program}"));
    }
    if matches!(program.as_str(), "shutdown" | "reboot" | "poweroff" | "halt")
        || program.starts_with("mkfs")
    {
        return Some(format!("system control tool {program}"));
    }
    if program == "dd" {
        for arg in args {
            let lower = arg.to_ascii_lowercase();
            if lower.starts_with("of=/dev/") {
                return Some("dd device write".to_string());
            }
            if lower.starts_with("of=") && is_sensitive_write_path(&arg[3..]) {
                return Some("dd sensitive target".to_string());
            }
        }
    }
    if program == "rm"
        && rm_has_recursive_force(args)
        && command_operands(args)
            .iter()
            .any(|target| is_root_or_system_target(target))
    {
        return Some("destructive recursive rm".to_string());
    }
    if program == "chmod"
        && chmod_is_world_writable(args)
        && command_operands(args)
            .iter()
            .skip(1)
            .any(|target| is_root_or_system_target(target))
    {
        return Some("world-writable chmod on sensitive path".to_string());
    }
    if let Some(reason) = direct_write_sensitive_target(&program, args) {
        return Some(reason);
    }
    for script in inline_scripts_for(unwrapped) {
        if let Some(reason) = scan_inline_script_hard_deny(&script) {
            return Some(reason);
        }
    }
    None
}

pub(super) fn contains_unescaped_shell_operator(arg: &str) -> bool {
    let mut escaped = false;
    let mut chars = arg.chars().peekable();
    while let Some(ch) = chars.next() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        match ch {
            '|' | ';' | '>' | '<' | '&' | '`' | '\n' | '\r' => return true,
            '$' if matches!(chars.peek(), Some('(')) => return true,
            _ => {}
        }
    }
    false
}

pub(super) fn git_subcommand(args: &[String]) -> Option<String> {
    let mut index = 0usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if arg == "--" {
            index += 1;
            continue;
        }
        if arg.starts_with('-') {
            if matches!(
                arg,
                "-C" | "-c"
                    | "--git-dir"
                    | "--work-tree"
                    | "--namespace"
                    | "--exec-path"
                    | "--super-prefix"
                    | "--config-env"
            ) {
                index += 2;
                continue;
            }
            index += 1;
            continue;
        }
        return Some(arg.to_ascii_lowercase());
    }
    None
}

pub(super) fn force_gated_decision(unwrapped: &[String], original: &[String]) -> Option<String> {
    let Some(first) = unwrapped.first() else {
        return None;
    };
    let program = normalize_program_name(first);
    let args = &unwrapped[1..];
    if is_shell_program(&program) {
        return Some(format!("shell execution {program}"));
    }
    if is_python_program(&program) && args.iter().any(|arg| python_script_flag(arg)) {
        return Some("inline python execution".to_string());
    }
    match program.as_str() {
        "node" if args.iter().any(|arg| node_script_flag(arg)) => {
            return Some("inline node execution".to_string());
        }
        "perl" if args.iter().any(|arg| perl_script_flag(arg)) => {
            return Some("inline perl execution".to_string());
        }
        "ruby" if args.iter().any(|arg| ruby_script_flag(arg)) => {
            return Some("inline ruby execution".to_string());
        }
        "php" if args.iter().any(|arg| php_script_flag(arg)) => {
            return Some("inline php execution".to_string());
        }
        "awk" | "gawk" | "mawk" if args.iter().any(|arg| is_awk_system_arg(arg)) => {
            return Some("awk system() execution".to_string());
        }
        "sed" if sed_in_place(args) => {
            return Some("sed in-place edit".to_string());
        }
        "git" if git_subcommand(args).as_deref() == Some("push") => {
            return Some("git push".to_string());
        }
        "curl" | "wget" | "scp" | "rsync" | "ssh" | "nc" | "ncat" | "docker"
        | "systemctl" | "sftp" | "ftp" | "telnet" | "socat" => {
            return Some(format!("high-risk external or write tool {program}"));
        }
        _ => {}
    }
    if original
        .iter()
        .any(|arg| contains_unescaped_shell_operator(arg))
        || unwrapped
            .iter()
            .any(|arg| contains_unescaped_shell_operator(arg))
    {
        return Some("shell operator in arguments".to_string());
    }
    if program == "rm" && rm_has_recursive_force(args) {
        return Some("recursive forced rm".to_string());
    }
    if program == "chmod" && chmod_is_world_writable(args) {
        return Some("world-writable chmod".to_string());
    }
    None
}

pub(crate) fn credential_mask(sample: &str) -> String {
    const KEYWORDS: [&str; 6] = ["authorization", "password", "secret", "bearer", "token", "key"];
    let bytes = sample.as_bytes();
    let mut masked = String::with_capacity(sample.len());
    let mut index = 0usize;
    while index < bytes.len() {
        if let Some(end) = match_sk_token(bytes, index) {
            masked.push_str("sk-<redacted>");
            index = end;
            continue;
        }
        if let Some((end, value_start)) = match_sensitive_assignment(sample, index, &KEYWORDS) {
            masked.push_str(&sample[index..value_start]);
            masked.push_str("<redacted>");
            index = end;
            continue;
        }
        match sample[index..].chars().next() {
            Some(ch) => {
                masked.push(ch);
                index += ch.len_utf8();
            }
            None => break,
        }
    }
    masked
}

pub(super) fn match_sk_token(bytes: &[u8], index: usize) -> Option<usize> {
    if index + 3 > bytes.len() || !bytes[index..index + 3].eq_ignore_ascii_case(b"sk-") {
        return None;
    }
    if index > 0 && bytes[index - 1].is_ascii_alphanumeric() {
        return None;
    }
    let mut end = index + 3;
    while end < bytes.len()
        && (bytes[end].is_ascii_alphanumeric() || bytes[end] == b'_' || bytes[end] == b'-')
    {
        end += 1;
    }
    if end.saturating_sub(index + 3) >= 8 {
        Some(end)
    } else {
        None
    }
}

pub(super) fn match_sensitive_assignment(
    sample: &str,
    index: usize,
    keywords: &[&str],
) -> Option<(usize, usize)> {
    let bytes = sample.as_bytes();
    for keyword in keywords {
        let keyword_end = index + keyword.len();
        if keyword_end > bytes.len()
            || !bytes[index..keyword_end].eq_ignore_ascii_case(keyword.as_bytes())
        {
            continue;
        }
        if index > 0 && bytes[index - 1].is_ascii_alphanumeric() {
            continue;
        }
        if keyword_end < bytes.len() && bytes[keyword_end].is_ascii_alphanumeric() {
            continue;
        }
        let mut separator = keyword_end;
        while separator < bytes.len() && (bytes[separator] == b' ' || bytes[separator] == b'\t') {
            separator += 1;
        }
        if separator >= bytes.len() || (bytes[separator] != b'=' && bytes[separator] != b':') {
            continue;
        }
        let mut value_start = separator + 1;
        while value_start < bytes.len() && bytes[value_start].is_ascii_whitespace() {
            value_start += 1;
        }
        if value_start >= bytes.len() {
            continue;
        }
        let mut value_end = value_start;
        while value_end < bytes.len() && !bytes[value_end].is_ascii_whitespace() {
            value_end += 1;
        }
        if keyword.eq_ignore_ascii_case("authorization")
            && value_end.saturating_sub(value_start) == 6
            && bytes[value_start..value_end].eq_ignore_ascii_case(b"bearer")
        {
            let mut next_start = value_end;
            while next_start < bytes.len() && bytes[next_start].is_ascii_whitespace() {
                next_start += 1;
            }
            if next_start < bytes.len() {
                let mut next_end = next_start;
                while next_end < bytes.len() && !bytes[next_end].is_ascii_whitespace() {
                    next_end += 1;
                }
                value_end = next_end;
            }
        }
        return Some((value_end, value_start));
    }
    None
}

pub(super) fn cleaned_argv_deny_sample(argv: &[String]) -> String {
    let joined = argv.join(" ");
    let cleaned: String = joined
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect();
    cleaned.trim().to_string()
}

pub(super) fn truncate_utf8_sample(sample: &str) -> String {
    let mut end = sample.len().min(MAX_ARGV_DENY_SAMPLE_BYTES);
    while end > 0 && !sample.is_char_boundary(end) {
        end -= 1;
    }
    sample[..end].to_string()
}

#[cfg(test)]
pub(super) fn argv_deny_sample(argv: &[String]) -> String {
    let cleaned = cleaned_argv_deny_sample(argv);
    truncate_utf8_sample(&cleaned)
}

pub(super) fn masked_argv_deny_sample(argv: &[String]) -> String {
    let cleaned = cleaned_argv_deny_sample(argv);
    let masked = credential_mask(&cleaned);
    truncate_utf8_sample(&masked)
}

