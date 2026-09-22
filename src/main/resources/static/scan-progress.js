// While a scan is queued or running, poll its status, fill the progress bar with
// "pages scanned of pages found", and reload once it finishes so the report appears.
(function () {
    "use strict";

    var POLL_MS = 2500;
    var ACTIVE_STATUSES = ["QUEUED", "RUNNING"];

    function isActive(status) {
        return ACTIVE_STATUSES.indexOf(status) !== -1;
    }

    document.addEventListener("DOMContentLoaded", function () {
        var progress = document.querySelector("[data-scan-progress]");
        if (!progress || !isActive(progress.getAttribute("data-status"))) {
            return;
        }

        var jobId = progress.getAttribute("data-job-id");
        var track = progress.querySelector(".scan-progress__track");
        var fill = progress.querySelector(".scan-progress__fill");
        var label = progress.querySelector(".scan-progress__label");
        var badge = document.querySelector(".meta-row .st");

        function showProgress(done, total) {
            if (!total) {
                return; // the crawl hasn't finished finding pages yet
            }
            var percent = Math.round((done / total) * 100);
            progress.hidden = false;
            fill.style.width = percent + "%";
            track.setAttribute("aria-valuenow", String(percent));
            label.textContent = "Scanned " + done + " of " + total + " page" + (total === 1 ? "" : "s");
        }

        var timer = setInterval(function () {
            fetch("/scans/" + jobId + "/status", { headers: { "Accept": "application/json" } })
                .then(function (res) {
                    if (res.status === 404) {
                        // no longer viewable - an anonymous report already spent its one view
                        clearInterval(timer);
                        return null;
                    }
                    return res.ok ? res.json() : null;
                })
                .then(function (job) {
                    if (!job) {
                        return;
                    }
                    if (!isActive(job.status)) {
                        clearInterval(timer);
                        window.location.reload();
                        return;
                    }
                    if (badge && badge.textContent.trim() !== job.status) {
                        badge.className = "st st--" + job.status;
                        badge.textContent = job.status;
                    }
                    showProgress(job.pagesDone, job.pagesTotal);
                })
                .catch(function () {
                    // transient network hiccup - next tick will retry
                });
        }, POLL_MS);
    });
})();
