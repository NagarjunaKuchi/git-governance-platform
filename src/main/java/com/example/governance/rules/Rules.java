package com.example.governance.rules;

import static com.example.governance.domain.Model.Criterion.*;
import static com.example.governance.domain.Model.Finding.*;

import com.example.governance.domain.Model.*;
import com.example.governance.policy.Policy;
import com.example.governance.policy.TicketProvider;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Collectors;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** All deterministic checks: pure functions of (snapshot, policy, now). */
public final class Rules {
    private Rules() {}

    private static final Pattern HTML_COMMENT = Pattern.compile("(?s)<!--.*?(-->|$)");
    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6}[ \\t]+(.+?)[ \\t#?:]*$");
    private static final Pattern CHECKBOX = Pattern.compile("(?m)^\\s*[-*] \\[[ xX]\\] +\\S.*$");
    private static final Pattern VAGUE = Pattern.compile(
            "(?i)^(wip|fix(es|ed)?|update[sd]?|changes?|misc|test(ing)?|temp|tmp|done|minor|stuff|commit)[.!\\s]*$");

    public static List<Finding> evaluate(PrSnapshot pr, Policy policy, Instant now) {
        var out = new ArrayList<Finding>();
        Matcher branch = Pattern.compile(policy.branchPattern()).matcher(pr.headBranch());
        boolean validBranch = branch.matches();
        String ticket = validBranch ? branch.group(2) : null;
        branching(pr, policy, now, validBranch ? branch.group(1) : null, out);
        traceability(pr, policy, ticket, out);
        description(pr, policy, out);
        size(pr, policy, out);
        commits(pr, ticket, out);
        review(pr, policy, now, out);
        ci(pr, policy, out);
        aiDisclosure(pr, out);
        return out;
    }

    public static Optional<String> branchType(PrSnapshot pr, Policy policy) {
        Matcher m = Pattern.compile(policy.branchPattern()).matcher(pr.headBranch());
        return m.matches() ? Optional.of(m.group(1)) : Optional.empty();
    }

    /** The ticket key in the branch name, if the name is well formed. */
    public static Optional<String> ticketKey(PrSnapshot pr, Policy policy) {
        Matcher m = Pattern.compile(policy.branchPattern()).matcher(pr.headBranch());
        return m.matches() ? Optional.of(m.group(2)) : Optional.empty();
    }

    private static void branching(PrSnapshot pr, Policy policy, Instant now, String type, List<Finding> out) {
        if (type == null || !policy.branchTypes().containsKey(type)) {
            out.add(fail(BRANCHING, "branch.name", 0.5, true, "Branch name does not match type/TICKET-ID-description",
                    pr.headBranch(), "Rename, for example feature/PROJ-123-user-authentication"));
        } else {
            out.add(pass(BRANCHING, "branch.name", "Branch name is valid"));
            int maxDays = policy.branchTypes().get(type).maxAgeDays();
            if (pr.branchCreatedAt() != null && Duration.between(pr.branchCreatedAt(), now).compareTo(Duration.ofDays(maxDays)) > 0) {
                out.add(fail(BRANCHING, "branch.age", 0.25, true, "Branch is older than " + maxDays + " days",
                        pr.headBranch(), "Start a fresh branch and merge sooner, or split the work"));
            }
        }
        if (!pr.strategyDocumentPresent()) {
            out.add(fail(BRANCHING, "branch.strategy-doc", 0.25, true, "No branching strategy document found",
                    pr.baseBranch(), "Add docs/BRANCHING.md to the target branch"));
        }
        Protection p = pr.protection();
        if (!p.available()) {
            out.add(advisory(BRANCHING, "branch.protection", 0.5,
                    "This repository cannot be protected on its current GitHub plan; merges are not blocked",
                    "Make the repository public or move to a paid plan"));
        } else if (!p.requiresPullRequest() || !p.requiresStatusCheck()) {
            out.add(fail(BRANCHING, "branch.protection", 0.5, true, "Protected branch settings are incomplete",
                    pr.baseBranch(), "Require pull requests and the governance check"));
        } else {
            out.add(pass(BRANCHING, "branch.protection", "Base branch is protected"));
        }
    }

    private static boolean mentions(String text, String ticket) {
        return Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(ticket) + "(?![0-9])").matcher(text).find();
    }

    private static void traceability(PrSnapshot pr, Policy policy, String key, List<Finding> out) {
        if (key == null) {
            out.add(fail(TRACEABILITY, "ticket.reference", 1, true, "No ticket ID in the branch name",
                    pr.headBranch(), "Use a branch name containing the ticket ID"));
            return;
        }
        Ticket t = pr.ticket();
        if (t == null || !key.equals(t.key()) || t.lookup() == TicketLookup.UNAVAILABLE) {
            out.add(pending(TRACEABILITY, "ticket.exists", "Waiting for the ticket system to confirm " + key));
        } else if (t.lookup() == TicketLookup.NOT_FOUND) {
            out.add(fail(TRACEABILITY, "ticket.exists", 1, true, "Ticket does not exist", key, policy.ticketProvider() == TicketProvider.GITHUB_ISSUES
                    ? "Use GH-<number> of an issue in this repository" : "Reference a real Jira ticket"));
        } else if (policy.allowedTicketStatuses().stream().noneMatch(s -> s.equalsIgnoreCase(t.status()))) {
            out.add(fail(TRACEABILITY, "ticket.status", 0.5, true, "Ticket status does not allow work",
                    key + " is " + t.status(), "Move the ticket to one of " + policy.allowedTicketStatuses()));
        } else {
            out.add(pass(TRACEABILITY, "ticket.exists", "Ticket " + key + " is valid"));
        }
        if (pr.commits().isEmpty()) {
            out.add(pending(TRACEABILITY, "ticket.commits", "Commit list is not available yet"));
            return;
        }
        var missing = pr.commits().stream()
                .filter(c -> c.parentCount() < 2 && !mentions(c.message(), key))
                .map(c -> c.sha().substring(0, Math.min(7, c.sha().length()))).toList();
        out.add(missing.isEmpty()
                ? pass(TRACEABILITY, "ticket.commits", "All commits reference " + key)
                : fail(TRACEABILITY, "ticket.commits", 0.5, true, "Commits without the ticket ID",
                        String.join(", ", missing), "Amend the messages to include " + key));
    }

    /** Heading (lower case) to the text below it, with template comments removed. */
    static Map<String, String> sections(String body) {
        String text = HTML_COMMENT.matcher(body == null ? "" : body).replaceAll("").replace("\r", "");
        var sections = new HashMap<String, String>();
        Matcher m = HEADING.matcher(text);
        String current = null;
        int start = 0;
        while (m.find()) {
            if (current != null) sections.merge(current, text.substring(start, m.start()).strip(), String::concat);
            current = m.group(1).strip().toLowerCase();
            start = m.end();
        }
        if (current != null) sections.merge(current, text.substring(start).strip(), String::concat);
        return sections;
    }

    private static Optional<String> section(Map<String, String> sections, String wanted) {
        String w = wanted.toLowerCase();
        return sections.entrySet().stream()
                .filter(e -> e.getKey().equals(w) || e.getKey().startsWith(w + " "))
                .map(Map.Entry::getValue).filter(v -> !v.isBlank()).findFirst();
    }

    private static void description(PrSnapshot pr, Policy policy, List<Finding> out) {
        var sections = sections(pr.body());
        var missing = new ArrayList<String>();
        for (String name : policy.requiredSections()) {
            var text = section(sections, name);
            boolean needsChecklist = name.equalsIgnoreCase("Acceptance criteria");
            if (text.isEmpty() || (needsChecklist && !CHECKBOX.matcher(text.get()).find())) missing.add(name);
        }
        out.add(missing.isEmpty()
                ? pass(PR_DESCRIPTION, "description.sections", "All required sections are filled")
                : fail(PR_DESCRIPTION, "description.sections", (double) missing.size() / policy.requiredSections().size(),
                        true, "Required sections are missing or empty", String.join(", ", missing),
                        "Fill in the PR template; acceptance criteria need a checklist"));
    }

    public static boolean excluded(String path, List<PathMatcher> matchers) {
        // "**/x" must also match x at the repository root.
        return matchers.stream().anyMatch(m -> m.matches(Path.of(path)) || m.matches(Path.of("_root", path)));
    }

    private static void size(PrSnapshot pr, Policy policy, List<Finding> out) {
        var matchers = policy.sizeExclusions().stream()
                .map(g -> FileSystems.getDefault().getPathMatcher("glob:" + g)).toList();
        var files = pr.files().stream().filter(f -> !excluded(f.path(), matchers)).toList();
        long lines = files.stream().mapToLong(f -> (long) f.additions() + f.deletions()).sum();
        String evidence = files.size() + " files, " + lines + " lines after exclusions";
        if (files.size() <= policy.maxFiles() && lines <= policy.maxLines()) {
            out.add(pass(PR_SIZE, "size.limit", evidence));
        } else {
            boolean twice = files.size() > 2L * policy.maxFiles() || lines > 2L * policy.maxLines();
            out.add(fail(PR_SIZE, "size.limit", twice ? 1 : 0.5, true, "PR is larger than the target", evidence,
                    "Split it into smaller PRs"));
        }
    }

    /** Words too common to show what a change is about. */
    private static final Set<String> COMMON_WORDS = Set.of("add", "added", "adds", "and", "are", "change", "changed",
            "changes", "code", "file", "files", "fix", "fixed", "fixes", "for", "from", "into", "java", "main", "new",
            "not", "src", "test", "tests", "that", "the", "this", "update", "updated", "updates", "use", "with");

    /**
     * A plain consistency check, not an understanding of the change: the title must share a word with a commit
     * subject or a changed path. Both are written by the author, so it catches unrelated titles, not dishonest ones.
     */
    private static void titleMatchesChange(PrSnapshot pr, List<Finding> out) {
        var title = words(pr.title().substring(pr.title().indexOf(": ") + 2));
        var change = new HashSet<String>();
        pr.commits().forEach(c -> change.addAll(words(c.message().lines().findFirst().orElse("")
                .replaceFirst("^[a-z]+(\\([^)]*\\))?!?: *", ""))));
        pr.files().forEach(f -> change.addAll(words(f.path())));
        boolean related = title.stream().anyMatch(t -> change.stream().anyMatch(c -> sameWord(t, c)));
        out.add(related
                ? pass(COMMIT_HYGIENE, "commit.title-matches-change", "PR title relates to the commits or changed files")
                : fail(COMMIT_HYGIENE, "commit.title-matches-change", 0.25, true,
                        "PR title shares no meaningful word with the commit messages or changed file names",
                        pr.title(), "Say in the title what this change does"));
    }

    private static Set<String> words(String text) {
        return Arrays.stream(text.split("[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])"))
                .map(w -> w.toLowerCase(Locale.ROOT))
                .filter(w -> w.length() >= 3 && !COMMON_WORDS.contains(w))
                .collect(Collectors.toSet());
    }

    /** Also matches close forms such as "login"/"logins" and "authenticate"/"authentication". */
    private static boolean sameWord(String a, String b) {
        return a.equals(b) || (a.length() >= 5 && b.length() >= 5 && a.regionMatches(0, b, 0, 5));
    }

    private static void commits(PrSnapshot pr, String ticket, List<Finding> out) {
        String scope = ticket == null ? "[A-Z][A-Z0-9]+-[0-9]+" : Pattern.quote(ticket);
        boolean ok = pr.title().matches("(feat|fix|refactor|perf|test|docs|build|ci|chore|style|revert)\\(" + scope + "\\)!?: \\S.{9,}");
        if (ok) titleMatchesChange(pr, out);
        out.add(ok
                ? pass(COMMIT_HYGIENE, "commit.pr-title", "PR title is a valid squash commit message")
                : fail(COMMIT_HYGIENE, "commit.pr-title", 0.5, true, "PR title is not a Conventional Commit with the ticket ID",
                        pr.title(), "Use type(TICKET): summary of at least 10 characters, for example feat(PROJ-123): add authentication framework"));
        var vague = pr.commits().stream().map(c -> c.message().lines().findFirst().orElse(""))
                .filter(s -> VAGUE.matcher(s.replaceFirst("^[a-z]+(\\([^)]*\\))?!?: *", "")
                        .replaceAll("\\b[A-Z][A-Z0-9]+-[0-9]+\\b:? *", "").strip()).matches())
                .toList();
        if (!vague.isEmpty()) {
            out.add(advisory(COMMIT_HYGIENE, "commit.vague", 0.25, "Vague commit messages: " + String.join("; ", vague),
                    "Say what changed and why"));
        }
        Boolean squash = pr.protection().squashOnly();
        if (squash == null) {
            out.add(pending(COMMIT_HYGIENE, "commit.squash", "Merge settings could not be read"));
        } else if (!squash) {
            out.add(fail(COMMIT_HYGIENE, "commit.squash", 0.25, true, "Merge methods other than squash are allowed",
                    pr.baseBranch(), "Allow squash merging only, in the ruleset or the repository settings"));
        }
    }

    private static boolean blocking(ReviewThread t) {
        return !t.firstComment().strip().matches("(?is)^(nit|optional|suggestion)\\b.*");
    }

    /** 24 hours of Monday to Friday, in UTC. Public holidays are not known. */
    public static boolean overOneWorkingDay(Instant from, Instant to) {
        long hours = 0;
        for (Instant t = from.plus(Duration.ofHours(1)); !t.isAfter(to) && hours <= 24; t = t.plus(Duration.ofHours(1))) {
            var day = t.atZone(ZoneOffset.UTC).getDayOfWeek();
            if (day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY) hours++;
        }
        return hours > 24;
    }

    private static void review(PrSnapshot pr, Policy policy, Instant now, List<Finding> out) {
        // Latest decisive review per human who is not the author. A plain comment does not change their verdict.
        var latest = new HashMap<String, Review>();
        pr.reviews().stream()
                .filter(r -> !r.bot() && !r.author().equalsIgnoreCase(pr.author()))
                .filter(r -> List.of("APPROVED", "CHANGES_REQUESTED", "DISMISSED").contains(r.state()))
                .sorted(Comparator.comparing(Review::submittedAt))
                .forEach(r -> latest.put(r.author().toLowerCase(), r));
        var requested = latest.values().stream().filter(r -> r.state().equals("CHANGES_REQUESTED")).map(Review::author).sorted().toList();
        long approvals = latest.values().stream()
                .filter(r -> r.state().equals("APPROVED") && pr.headSha().equals(r.commitSha())).count();
        if (!requested.isEmpty()) {
            out.add(fail(REVIEW, "review.changes-requested", 0.5, true, "Changes were requested",
                    String.join(", ", requested), "Address the feedback and ask for another review"));
        }
        out.add(approvals >= policy.minApprovals()
                ? pass(REVIEW, "review.approval", approvals + " approval(s) on the latest commit")
                : pending(REVIEW, "review.approval", "Waiting for approval of the latest commit by someone other than the author"));
        long open = pr.threads().stream().filter(t -> !t.resolved() && blocking(t)).count();
        if (open > 0) {
            out.add(fail(REVIEW, "review.threads", 0.5, true, "Unresolved blocking conversations", open + " open",
                    "Resolve them; prefix optional comments with nit: or suggestion:"));
        }
        if (latest.isEmpty() && pr.readyForReviewAt() != null && overOneWorkingDay(pr.readyForReviewAt(), now)) {
            out.add(advisory(REVIEW, "review.turnaround", 0, "No review after more than one working day",
                    "Remind the reviewer"));
        }
    }

    private static void ci(PrSnapshot pr, Policy policy, List<Finding> out) {
        double share = 1.0 / policy.mandatoryChecks().size();
        for (String name : policy.mandatoryChecks()) {
            String id = "ci." + name;
            var runs = pr.checks().stream()
                    .filter(c -> c.name().equals(name) && c.appSlug().equals(policy.ciAppSlug())).toList();
            // Any unfinished run keeps it pending; any non-success run fails it.
            if (runs.isEmpty() || runs.stream().anyMatch(c -> !"completed".equals(c.status()))) {
                out.add(pending(CI, id, "Waiting for check '" + name + "'"));
            } else if (runs.stream().allMatch(c -> "success".equals(c.conclusion()))) {
                out.add(pass(CI, id, "Check '" + name + "' succeeded"));
            } else {
                out.add(fail(CI, id, share, true, "Mandatory check did not succeed", name + ": "
                        + runs.stream().map(c -> String.valueOf(c.conclusion())).toList(), "Fix the failure and push again"));
            }
        }
    }

    private static void aiDisclosure(PrSnapshot pr, List<Finding> out) {
        String text = section(sections(pr.body()), "AI assistance").orElse("");
        boolean none = text.matches("(?ims).*^\\s*[-*] \\[x\\] +No AI\\b.*");
        boolean assisted = text.matches("(?ims).*^\\s*[-*] \\[x\\] +AI[- ]assisted\\b.*");
        if (none == assisted) {
            out.add(fail(AI_GOVERNANCE, "ai.disclosure", 1, true, "AI assistance is not disclosed",
                    "Section 'AI assistance' needs exactly one ticked box", "Tick 'No AI used' or 'AI assisted'"));
            return;
        }
        out.add(pass(AI_GOVERNANCE, "ai.disclosure", "Disclosure provided"));
        boolean tests = pr.files().stream().anyMatch(f -> f.path().matches("(?i)(.*/)?(tests?|__tests__)/.*|.*(Test|Tests|IT)\\.java|.*\\.(test|spec)\\.[jt]sx?|(.*/)?test_[^/]+\\.py"));
        if (assisted && !tests) {
            out.add(advisory(AI_GOVERNANCE, "ai.tests", 0.5, "AI-assisted change without test changes", "Add tests"));
        }
    }
}
