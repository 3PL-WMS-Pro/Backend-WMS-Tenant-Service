// GRN print layout: print "Date Received" as a date (dd-MM-yyyy), like the GIN's "Date Issued".
//
// The live GRN template (shared by every tenant, in wms_pro_tenants.document_templates) renders
// `th:text="${data.dateReceived}"` with no formatting, so a GRN printed the raw value, e.g.
// "2026-11-03T00:00" — a date with a meaningless time. Infinity reported the GRN time as wrong.
// DefaultTemplateSeeder only seeds when no default exists, so the database copy is the live one.
//
// Run against the wms_pro_tenants database. Dry run unless APPLY=true:
//   mongosh "<uri>/wms_pro_tenants?…" --eval 'var APPLY = true' fix_grn_date_received_format.js
// The template is read per GRN (Thymeleaf caching is off), so it applies to the next GRN printed.
// Every changed template is copied to document_template_backup first; to undo, restore its
// htmlTemplate from there.
const apply = (typeof APPLY !== 'undefined') && APPLY === true;
const runAt = new Date();
const RAW = 'th:text="${data.dateReceived}"';
const FORMATTED = "th:text=\"${data.dateReceived != null ? #temporals.format(data.dateReceived, 'dd-MM-yyyy') : '-'}\"";

print('mode: ' + (apply ? 'APPLY' : 'DRY RUN') + '  runAt: ' + runAt.toISOString());
const targets = db.document_templates.find({ documentType: 'GRN', htmlTemplate: { $regex: 'th:text="\\$\\{data\\.dateReceived\\}"' } }).toArray();
print('GRN templates with the raw Date Received: ' + targets.length);

targets.forEach((t) => {
  const count = t.htmlTemplate.split(RAW).length - 1;
  print(`  ${t._id}  "${t.templateName}"  v${t.templateVersion}  active=${t.isActive}  occurrences=${count}`);
  if (count !== 1) throw new Error('expected exactly one raw Date Received in ' + t._id + ', found ' + count);
  if (apply) {
    db.document_template_backup.insertOne({ runAt, reason: 'GRN Date Received printed raw; formatted as dd-MM-yyyy', template: t });
    const res = db.document_templates.updateOne(
      { _id: t._id, htmlTemplate: t.htmlTemplate },
      { $set: { htmlTemplate: t.htmlTemplate.replace(RAW, FORMATTED), updatedAt: runAt } }
    );
    print('    updated: ' + res.modifiedCount);
  }
});
