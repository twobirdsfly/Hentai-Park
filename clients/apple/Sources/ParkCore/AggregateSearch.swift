import Foundation
import CoreFoundation

public struct SiteQuerySuggestion: Sendable {
  public let keyword, label, subtitle: String
}

extension SiteWork {
  public var onlyPreviews: Bool {
    func marked(_ value:Any?) -> Bool {
      guard let n=value as? NSNumber,CFGetTypeID(n)==CFBooleanGetTypeID() else{return false}
      return n.boolValue
    }
    if marked(listingField("previewOnly")) {return true}
    let media=(listingField("media") as? [Any] ?? []).compactMap { $0 as? [String:Any] }
    return !media.isEmpty && media.allSatisfy { marked($0["previewOnly"]) }
  }
}

public struct SearchScope: Sendable {
  public let sites: [InstalledSite]
  public let excluded: Set<String>
  fileprivate let referenceDomains: [String: String]

  public var included: [InstalledSite] { sites.filter { !excluded.contains($0.key) } }

  // Match the active scope locally. Do not rebuild the plugin catalog on every keystroke.
  public func identifiers(for word: String) async -> [String: String] {
    var patterns = [String: String]()
    for site in included where site.detail {
      if let pattern = site.workIDPattern, !pattern.isEmpty { patterns[site.key] = pattern }
    }
    return matchingWorkIds(patterns: patterns, query: word)
  }
}

extension ProgressSession {
  public static let searchLanguages = ["zh-CN","zh-TW","en","ja","ko","es","ru","ar"]
  public func searchTranslationTargets() async throws -> [String] {
    struct Selected: Decodable,Sendable {let translateTargets: [String]?}
    let stored=try await preferences(Selected.self).translateTargets
    return Self.searchLanguages.filter {stored?.contains($0) ?? true}
  }
  public func setSearchTranslationTargets(_ values:[String]) async throws {
    guard values.allSatisfy(Self.searchLanguages.contains) else{throw SiteReadError.malformed}
    let canonical=Self.searchLanguages.filter(values.contains)
    let raw=String(decoding:try JSONEncoder().encode(canonical),as:UTF8.self)
    try await run {store,_ in try store.savePreference(name:"translateTargets",json:raw)}
  }
  public func querySuggestions(_ library:SourceLibrary,site:InstalledSite,keyword:String,locale:String,
    confirmation: ManualRead? = nil) async throws -> [SiteQuerySuggestion]{
    let word=keyword.trimmingCharacters(in:.whitespacesAndNewlines)
    guard site.searchSuggestions,!word.isEmpty,word.utf8.count<=4096 else{return []}
    var dictionary:[Any]=[]
    for language in locale=="zh-Hans" ? [locale] : [locale,"zh-Hans"] {
      if let pack=try await tagDictionary(source:site.key,locale:language),
         let rows=try JSONSerialization.jsonObject(with:Data(pack.suggestions(query:word).utf8)) as? [Any],!rows.isEmpty {dictionary=rows;break}
    }
    let args=try JSONSerialization.data(withJSONObject:[word,["dictionary":dictionary]])
    let raw=try await siteRead(library,site:site.key,method:.searchSuggestions,arguments:String(decoding:args,as:UTF8.self),confirmation:confirmation)
    guard let rows=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [[String:Any]] else{throw SiteReadError.malformed}
    var seen=Set<String>(),found=[SiteQuerySuggestion]()
    for row in rows {
      guard let k=row["keyword"] as? String,!k.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,seen.insert(k).inserted else{continue}
      found.append(SiteQuerySuggestion(keyword:k,label:row["label"] as? String ?? k,subtitle:row["subtitle"] as? String ?? ""))
      if found.count==20 {break}
    }
    return found
  }
  public func suggestQueries(_ library:SourceLibrary,site:InstalledSite,keyword:String,locale:String)async throws->[String]{
    try await querySuggestions(library,site:site,keyword:keyword,locale:locale).map(\.keyword)
  }
  public func searchHistory(_ scope: [String], edit: KeywordHistoryEdit = .read) async throws -> [String] {
    try await run { store, _ in try store.keywordHistory(scope: scope, edit: edit) }
  }


  public func searchScope(_ library: SourceLibrary, category: String? = nil, preferred: String? = nil, metadataOnly: Bool = false) async throws -> SearchScope {
    struct Scope: Decodable, Sendable {
      let aggregateExcluded: [String]?
      let domainOrder: [String]?
      let homeDimension: String?
      let homeMedia: String?
    }
    let settings = try await preferences(Scope.self)
    let domains = discoveryDomains(order: settings.domainOrder ?? [],
                                   dimension: settings.homeDimension ?? "all", media: settings.homeMedia ?? "all")
    let referenceCategories = category.map { [$0] } ?? domains
    var referenceDomains = [String: String]()
    let available = try await installedSites(library).filter { site in
      guard site.searchEnabled else { return false }
      if metadataOnly {
        guard site.search == true || site.metadataSearch,
              let domain = referenceCategories.first(where: { site.offersReference(in: $0) }) else { return false }
        referenceDomains[site.key] = domain
        return true
      }
      return site.search == true && site.isBrowsableSite
        && (category.map { allowed in site.category == allowed } ?? domains.contains(site.category ?? ""))
    }
    if let preferred {
      let selected = preferred == "preferred" ? available.first : available.first { $0.key == preferred }
      return SearchScope(sites: selected.map { [$0] } ?? [], excluded: [], referenceDomains: referenceDomains)
    }
    return SearchScope(sites: available, excluded: Set(settings.aggregateExcluded ?? []), referenceDomains: referenceDomains)
  }

  public func setSearchExcluded(_ keys: Set<String>) async throws {
    let json = String(decoding: try JSONEncoder().encode(keys.sorted()), as: UTF8.self)
    try await run { store, _ in try store.savePreference(name: "aggregateExcluded", json: json) }
  }

  private static let curatedSearchTerms: [String: [String: String]] = [
    "抖音": ["en": "tiktok", "ja": "ティックトック", "ko": "틱톡"],
    "原神": ["en": "genshin impact", "ja": "原神", "ko": "원신"],
    "牛头人": ["en": "ntr", "ja": "寝取り"],
    "黑丝": ["en": "black stockings", "ja": "黒スト"],
    "白丝": ["en": "white stockings", "ja": "白スト"],
    "丝袜": ["en": "stockings", "ja": "ストッキング"],
    "女仆": ["en": "maid", "ja": "メイド"],
    "人妻": ["en": "milf", "ja": "人妻"],
    "无码": ["en": "uncensored", "ja": "無修正"],
    "步兵": ["en": "uncensored", "ja": "無修正"],
    "有码": ["en": "censored"],
    "骑兵": ["en": "censored"],
    "里番": ["en": "hentai"],
    "本子": ["en": "doujinshi"],
    "巨乳": ["en": "big breasts"],
    "百合": ["en": "yuri"],
    "耽美": ["en": "yaoi"],
    "中文字幕": ["en": "chinese subtitle"],
  ]

  public static func searchKeywordScript(_ keyword: String) -> String? {
    let trimmed = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, !trimmed.contains("://") else { return nil }
    if trimmed.unicodeScalars.contains(where: {
      (0x3400...0x4DBF).contains($0.value) || (0x4E00...0x9FFF).contains($0.value) || (0xF900...0xFAFF).contains($0.value)
    }) { return "zh" }
    if trimmed.unicodeScalars.contains(where: { (0x3040...0x30FF).contains($0.value) }) { return "ja" }
    if trimmed.unicodeScalars.contains(where: {
      (0xAC00...0xD7AF).contains($0.value) || (0x1100...0x11FF).contains($0.value)
    }) { return "ko" }
    let scalars = trimmed.unicodeScalars
    let ascii = scalars.allSatisfy {
      ($0.value < 128 && (CharacterSet.alphanumerics.contains($0) || " '&.-+".unicodeScalars.contains($0)))
    }
    let alphaCount = scalars.filter { ($0.value >= 65 && $0.value <= 90) || ($0.value >= 97 && $0.value <= 122) }.count
    let digitCount = scalars.filter { $0.value >= 48 && $0.value <= 57 }.count
    let codeLike = !trimmed.contains(" ") && digitCount > 0 && alphaCount <= 5
    return (ascii && alphaCount > 0 && !codeLike) ? "en" : nil
  }

  public static func siteSearchTargets(language: String, queryScript: String) -> [String] {
    let raw = language.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    guard !raw.isEmpty else { return [] }
    let base = raw.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? ""
    let targets: [String]
    switch base {
    case "zh", "chinese":
      targets = ["hant", "tw", "hk", "mo"].contains(where: raw.contains) ? ["zh-TW"] : ["zh-CN"]
    case "multi":
      targets = ["en", "ja"]
    case "ja", "japanese":
      targets = ["ja"]
    case "ko", "korean":
      targets = ["ko"]
    case "en", "english":
      targets = ["en"]
    case "es", "spanish":
      targets = ["es"]
    case "ru", "russian":
      targets = ["ru"]
    case "ar", "arabic":
      targets = ["ar"]
    default:
      targets = ["en"]
    }
    return targets.filter { !(queryScript == "zh" && $0 == "zh-CN") && $0 != queryScript }
  }

  // 站点登记的语言不可全信：中文站可能挂英文内容、英文站可能收日文内容，
  // 每个站点都广播全部译词，只排除与查询词相同文字的目标。
  public static func allSearchTargets(queryScript: String) -> [String] {
    ["en", "ja", "ko", "es", "ru", "ar", "zh-TW"]
      .filter { $0 != queryScript && !(queryScript == "zh" && $0 == "zh-TW") }
  }

  public func autoTranslateSiteTerms(_ library: SourceLibrary, keyword: String, sites: [InstalledSite]) async -> [String: [String]] {
    let trimmed = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, let script = Self.searchKeywordScript(trimmed) else { return [:] }
    guard (try? await privacySettings().autoTranslateSearch) ?? true else { return [:] }
    // 站点语言不可全信，每个站点都广播全部译词；翻译次数只取决于目标语言数。
    let targets = Self.allSearchTargets(queryScript: script)
    guard !targets.isEmpty else { return [:] }
    var translated = [String: String]()
    for target in targets {
      if Task.isCancelled { return [:] }
      if let hit = Self.curatedSearchTerms[trimmed]?[target] {
        translated[target] = hit
      } else if let result = try? await translateTag(trimmed, locale: target, library: library) {
        let word = result.trimmingCharacters(in: .whitespacesAndNewlines)
        if !word.isEmpty {
          translated[target] = (target == "en" && word.lowercased() == "tik tok") ? "tiktok" : word
        }
      }
    }
    guard !translated.isEmpty else { return [:] }
    var seen = Set([trimmed.lowercased()])
    var list = [trimmed]
    for target in targets {
      if let word = translated[target], seen.insert(word.lowercased()).inserted {
        list.append(word)
      }
    }
    guard list.count > 1 else { return [:] }
    var out = [String: [String]]()
    for site in sites {
      out[site.key] = list
    }
    return out
  }
}

public struct SiteSearchSection: Identifiable, Sendable {
  public let site: InstalledSite
  public var id: String { site.key }
  public fileprivate(set) var items: [SiteWork] = []
  public fileprivate(set) var page = 0
  fileprivate var cursor: String?
  public fileprivate(set) var hasNext = true
  public fileprivate(set) var busy = true
  public fileprivate(set) var error: Error?
  public fileprivate(set) var total: Int?
}

/// 每次提交的检索词拥有独立的分页状态与请求。离开或提交新词时取消整个检索。
public actor AggregateSearch {
  private struct Lane {
    var page=0, cursor:String?, more=true, cursors=Set<String>()
  }
  private var lanes=[String:[String:Lane]]()
  public nonisolated let updates: AsyncStream<[SiteSearchSection]>
  private let publish: AsyncStream<[SiteSearchSection]>.Continuation
  private let session: ProgressSession
  private let library: SourceLibrary
  private let keyword: String
  private let words: [String]
  private let revealBlocked: Bool
  private let referenceDomains: [String: String]
  private let order: [String]
  private var rows: [String: SiteSearchSection]
  private var pending: [String]
  private var running: [String: Task<Void, Never>] = [:]
  private var closed = false
  /// 按站点语言定向的检索词；为空表示所有站点共用 words（手动多语言搜索的广播行为）。
  private let siteTerms: [String: [String]]

  public init(session: ProgressSession, library: SourceLibrary, keyword: String, scope: SearchScope, revealBlocked: Bool = false, translatedKeywords:[String] = [], siteTerms:[String:[String]] = [:]) {
    self.session = session
    self.library = library
    self.keyword = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
    self.siteTerms = siteTerms
    var seen=Set<String>()
    words=([keyword]+translatedKeywords.prefix(8)).map{$0.trimmingCharacters(in:.whitespacesAndNewlines)}.filter{!$0.isEmpty && seen.insert($0.lowercased()).inserted}
    self.revealBlocked = revealBlocked
    referenceDomains = scope.referenceDomains
    let included = self.keyword.isEmpty ? [] : scope.included
    order = included.map(\.key)
    pending = order
    rows = Dictionary(uniqueKeysWithValues: included.map { ($0.key, SiteSearchSection(site: $0)) })
    let channel = AsyncStream<[SiteSearchSection]>.makeStream(bufferingPolicy: .bufferingNewest(1))
    updates = channel.stream
    publish = channel.continuation
  }

  public func start() {
    send()
    schedule()
  }

  public func more(site: String) {
    guard !closed, var row = rows[site], !row.busy, row.hasNext else { return }
    row.busy = true
    row.error = nil
    rows[site] = row
    pending.append(site)
    send()
    schedule()
  }

  public func close() {
    guard !closed else { return }
    closed = true
    pending.removeAll()
    running.values.forEach { $0.cancel() }
    running.removeAll()
    publish.finish()
  }

  private func schedule() {
    while !closed && running.count < 6 && !pending.isEmpty {
      let id = pending.removeFirst()
      guard let row = rows[id] else { continue }
      running[id] = Task { await fetch(row) }
    }
  }

  private func fetch(_ previous: SiteSearchSection) async {
    var row = previous
    do {
      let terms = siteTerms[row.id] ?? words
      var nextLanes=lanes[row.id] ?? [:], pages=[[SiteWork]](),failure:Error?
      for word in terms {
        var lane=nextLanes[word] ?? Lane()
        guard lane.more else{continue}
        do {
          try Task.checkCancellation()
          let next=try await session.readSitePage(library,site:row.site,keyword:word,page:lane.page+1,cursor:lane.cursor,
                                            referenceDomain:referenceDomains[row.id],revealBlocked:revealBlocked,strictCursor:true)
          if let c=next.cursor,!c.isEmpty,next.hasNext,!lane.cursors.insert(c).inserted {throw SiteReadError.malformed}
          if terms.count == 1 && row.page == 0 && next.total != nil { row.total = next.total }
          lane.page+=1;lane.cursor=next.cursor;lane.more=next.hasNext;nextLanes[word]=lane;pages.append(next.items)
        }catch is CancellationError {throw CancellationError()}catch {failure=error}
      }
      if pages.isEmpty,let failure{throw failure}
      try Task.checkCancellation()
      var ids=Set(row.items.map(\.id))
      for i in 0..<(pages.map(\.count).max() ?? 0) {for group in pages where i<group.count && ids.insert(group[i].id).inserted {row.items.append(group[i])}}
      lanes[row.id]=nextLanes;row.page+=1
      row.hasNext=terms.contains{ nextLanes[$0]?.more != false }
    } catch { row.error = error }
    guard !closed, !Task.isCancelled else { return }
    row.busy = false
    rows[row.id] = row
    running.removeValue(forKey: row.id)
    send()
    schedule()
  }

  private func send() {
    publish.yield(order.compactMap { rows[$0] })
  }
}
