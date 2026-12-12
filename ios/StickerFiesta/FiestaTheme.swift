import SwiftUI

let accentInk = Color(uiColor: UIColor { traits in
    if traits.userInterfaceStyle == .dark {
        return UIColor(red: 0.824, green: 0.702, blue: 1.000, alpha: 1)
    }
    return UIColor(red: 0.478, green: 0.180, blue: 0.902, alpha: 1)
})

let fiestaCanvas = Color(uiColor: UIColor { traits in
    if traits.userInterfaceStyle == .dark {
        return UIColor(red: 0.090, green: 0.071, blue: 0.059, alpha: 1) // #17120F warm espresso
    }
    return UIColor(red: 1.000, green: 0.984, blue: 0.949, alpha: 1) // #FFFBF2 sunlit cream
})

let fiestaTile = Color(uiColor: UIColor { traits in
    if traits.userInterfaceStyle == .dark {
        return UIColor(red: 0.192, green: 0.149, blue: 0.125, alpha: 1) // #312620
    }
    return UIColor(red: 0.980, green: 0.953, blue: 0.890, alpha: 1) // #FAF3E3
})

let fiestaPomPomPink = Color(uiColor: UIColor { traits in
    if traits.userInterfaceStyle == .dark {
        return UIColor(red: 1.000, green: 0.420, blue: 0.651, alpha: 1) // #FF6BA6
    }
    return UIColor(red: 1.000, green: 0.369, blue: 0.612, alpha: 1) // #FF5E9C
})

let fiestaPurple = Color(red: 0.486, green: 0.227, blue: 0.929)

struct FiestaMascot: View {
    var body: some View {
        ZStack {
            Circle().fill(fiestaTile)
            Image("AppLogo")
                .resizable()
                .scaledToFit()
                .padding(8)
                .rotationEffect(.degrees(-7))
                .shadow(color: .black.opacity(0.14), radius: 5, y: 5)
            Image(systemName: "sparkles")
                .font(.title)
                .foregroundStyle(.orange)
                .offset(x: 87, y: -50)
            Image(systemName: "star.fill")
                .foregroundStyle(fiestaPomPomPink)
                .rotationEffect(.degrees(-15))
                .offset(x: -85, y: 42)
            Image(systemName: "sparkle")
                .font(.title2)
                .foregroundStyle(accentInk)
                .offset(x: -76, y: -64)
        }
        .frame(width: 168, height: 168)
        .accessibilityHidden(true)
    }
}
