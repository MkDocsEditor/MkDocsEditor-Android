/*
 * The app's side of the print template (PreviewPage.printHtml): renders the page with the renderer of MkDocsEditor-Web
 * and gets it ready for the print with its prepareForPrint (docs/pdf.md of the backend). The app answers the images
 * and the stills of 3D models by their paths, so both hooks hand the path back as it is.
 */
(function () {
  'use strict'

  var bridge = window.MkDocsPrintBridge

  function samePath(src) {
    return Promise.resolve(src)
  }

  function describe(error) {
    return String((error && error.stack) || error)
  }

  window.MkDocsPrint = {
    /**
     * @param source the markdown of the page
     * @param options header ({title, path, changed, url}), wikiUrl and pagePath of prepareForPrint
     */
    start: function (source, options) {
      var root = document.getElementById('content')
      try {
        root.innerHTML = MkDocsRenderer.renderPage(source).html
      } catch (e) {
        bridge.failed(describe(e))
        return
      }
      MkDocsRenderer.prepareForPrint(root, {
        resolveImage: samePath,
        modelStill: samePath,
        header: options.header,
        wikiUrl: options.wikiUrl || undefined,
        pagePath: options.pagePath,
      }).then(
        function (result) {
          bridge.ready(JSON.stringify(result.missingImages || []))
        },
        function (e) {
          bridge.failed(describe(e))
        }
      )
    },
  }

  // the last script of the page: from here on the app can start
  if (bridge) bridge.pageReady()
})()
