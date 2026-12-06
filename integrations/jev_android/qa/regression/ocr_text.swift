import AppKit
import Foundation
import Vision

guard CommandLine.arguments.count == 2 || CommandLine.arguments.count == 3 else {
    fputs("usage: ocr_text.swift IMAGE [--boxes]\n", stderr)
    exit(2)
}

let path = CommandLine.arguments[1]
let showBoxes = CommandLine.arguments.count == 3 && CommandLine.arguments[2] == "--boxes"
guard let image = NSImage(contentsOfFile: path),
      let cgImage = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
    fputs("cannot load image: \(path)\n", stderr)
    exit(3)
}

let request = VNRecognizeTextRequest()
request.recognitionLevel = .accurate
request.recognitionLanguages = ["zh-Hans", "en-US"]
request.usesLanguageCorrection = true
let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
try handler.perform([request])
for observation in request.results ?? [] {
    if let text = observation.topCandidates(1).first?.string {
        if showBoxes {
            let box = observation.boundingBox
            print("\(text)\t\(box.origin.x), \(box.origin.y), \(box.size.width), \(box.size.height)")
        } else {
            print(text)
        }
    }
}
